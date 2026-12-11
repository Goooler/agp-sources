/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.build.api.component.impl.features

import com.android.build.api.variant.BuildConfigField
import com.android.build.gradle.internal.component.ComponentCreationConfig
import com.android.build.gradle.internal.component.HostTestCreationConfig
import com.android.build.gradle.internal.component.TestComponentCreationConfig
import com.android.build.gradle.internal.component.features.BuildConfigCreationConfig
import com.android.build.gradle.internal.core.dsl.features.BuildConfigDslInfo
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.services.VariantServices
import com.android.build.gradle.options.BooleanOption
import com.android.builder.compiling.BuildConfigType
import java.io.Serializable
import java.util.concurrent.Callable
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Provider

class BuildConfigCreationConfigImpl(
  private val component: ComponentCreationConfig,
  private val dslInfo: BuildConfigDslInfo,
  private val internalServices: VariantServices,
) : BuildConfigCreationConfig {

  internal val internalBuildConfigFields: MapProperty<String, BuildConfigField<out Serializable>> by lazy {
    internalServices.mapPropertyOf(String::class.java, BuildConfigField::class.java, dslInfo.getBuildConfigFields())
  }

  private var buildConfigFieldsAccessed = false
  private val onFallbackToJavaSourceCallbacks = mutableListOf<() -> Unit>()

  // Set when the component is finalized. From then on, accessing buildConfigFields no longer switches to Java source.
  private var lockedBuildConfigType: BuildConfigType? = null

  override val buildConfigFields: MapProperty<String, BuildConfigField<out Serializable>>
    get() {
      if (lockedBuildConfigType == null && !buildConfigFieldsAccessed) {
        val wasJar = buildConfigType == BuildConfigType.JAR
        buildConfigFieldsAccessed = true
        if (wasJar) {
          onFallbackToJavaSourceCallbacks.forEach { it() }
          onFallbackToJavaSourceCallbacks.clear()
        }
      }
      return internalBuildConfigFields
    }

  /** Runs [callback] now if BuildConfig is generated as Java source, or later if it falls back to it before the type is locked. */
  internal fun onFallbackToJavaSource(callback: () -> Unit) {
    if (buildConfigType == BuildConfigType.JAVA_SOURCE) {
      callback()
    } else if (lockedBuildConfigType == null) {
      onFallbackToJavaSourceCallbacks.add(callback)
    }
  }

  /** Called when the component is finalized: fixes [buildConfigType] and drops the pending fallback callbacks. */
  internal fun lockBuildConfigType() {
    lockedBuildConfigType = buildConfigType
    onFallbackToJavaSourceCallbacks.clear()
  }

  @Deprecated("Deprecated in superclass")
  override val dslBuildConfigFields: Map<String, BuildConfigField<out Serializable>>
    get() = dslInfo.getBuildConfigFields()

  override val compiledBuildConfig: FileCollection
    get() =
      internalServices.fileCollection(
        Callable {
          val files = mutableListOf<Provider<RegularFile>>()
          if (buildConfigType == BuildConfigType.JAR && component !is HostTestCreationConfig) {
            files.add(component.artifacts.get(InternalArtifactType.COMPILE_BUILD_CONFIG_JAR))
          }
          if (
            component is TestComponentCreationConfig &&
              component.mainVariant.buildConfigCreationConfig?.buildConfigType == BuildConfigType.JAR
          ) {
            files.add(component.mainVariant.artifacts.get(InternalArtifactType.COMPILE_BUILD_CONFIG_JAR))
          }
          files
        }
      )

  override val buildConfigType: BuildConfigType
    get() =
      lockedBuildConfigType
        ?: if (
          internalServices.projectOptions[BooleanOption.ENABLE_BUILD_CONFIG_AS_BYTECODE] &&
            dslBuildConfigFields.none() &&
            !buildConfigFieldsAccessed
        ) {
          BuildConfigType.JAR
        } else {
          BuildConfigType.JAVA_SOURCE
        }
}
