/*
 * Copyright (C) 2025 The Android Open Source Project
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

package com.android.build.gradle.internal.dependency

import com.android.build.gradle.internal.publishing.AndroidArtifacts
import com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactScope
import com.android.build.gradle.internal.publishing.AndroidArtifacts.ConsumedConfigType
import com.android.build.gradle.internal.publishing.getAttributes
import com.android.build.gradle.options.ProjectOptions
import org.gradle.api.Action
import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.artifacts.ArtifactCollection
import org.gradle.api.artifacts.ArtifactView
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolutionResult
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.file.FileCollection
import org.gradle.api.model.ObjectFactory

/** Resolvable dependencies of a test suite. Do not resolve these configurations before execution phase. */
class TestSuiteSourceClasspath(
  /** The test suite classpath that can be used to compile the test suite sources */
  val compileClasspath: Configuration,

  /** The test suite runtime classpath that can be used to package in the resulting test APK depending on source type. */
  val runtimeClasspath: Configuration,

  /** The test suite host runtime classpath that can be used when configuring the host test task. */
  val hostRuntimeClasspath: Configuration,

  /**
   * The test engines classpath that contains only test engine dependencies (LayoutLib, test runners) without application runtime
   * dependencies.
   */
  val enginesClasspath: NamedDomainObjectProvider<Configuration>,

  /**
   * Identifies the [LayoutlibExtractor] registration that extracts the layoutlib runtime distribution for this test suite. See
   * [LayoutlibExtractor.LAYOUTLIB_CONSUMER_ATTRIBUTE].
   */
  val layoutlibConsumerId: String,
  val objectFactory: ObjectFactory,
  private val projectOptions: ProjectOptions,
) : ResolutionResultProvider {

  /**
   * Resolves the requested [artifactType] from the isolated [enginesClasspath], containing test engines (such as LayoutLib and test
   * runners) without application runtime dependencies.
   */
  fun getEnginesClasspathArtifacts(artifactType: AndroidArtifacts.ArtifactType): FileCollection {
    val attributesAction = Action { container: AttributeContainer ->
      container.attribute(AndroidArtifacts.ARTIFACT_TYPE, artifactType.type)
      artifactType.getAttributes { type, name -> objectFactory.named(type, name) }.addAttributesToContainer(container)
    }

    return enginesClasspath
      .get()
      .incoming
      .artifactView { config: ArtifactView.ViewConfiguration ->
        config.attributes(attributesAction)
      }
      .files
  }

  /** The directory the layoutlib runtime distribution of this test suite was extracted into, framework resources included. */
  fun getExtractedLayoutlibDataDir(): FileCollection =
    enginesClasspath
      .get()
      .incoming
      .artifactView { config: ArtifactView.ViewConfiguration ->
        config.attributes { container ->
          container.attribute(AndroidArtifacts.ARTIFACT_TYPE, AndroidArtifacts.ArtifactType.EXTRACTED_LAYOUTLIB.type)
          container.attribute(LayoutlibExtractor.LAYOUTLIB_CONSUMER_ATTRIBUTE, layoutlibConsumerId)
        }
        config.componentFilter { id ->
          id is ModuleComponentIdentifier &&
            id.group == LayoutlibExtractor.LAYOUTLIB_GROUP &&
            id.module == LayoutlibExtractor.LAYOUTLIB_RUNTIME_MODULE
        }
      }
      .artifacts
      .artifactFiles

  fun getRuntimeClasspathArtifacts(artifactType: AndroidArtifacts.ArtifactType): FileCollection {
    val attributesAction = Action { container: AttributeContainer ->
      container.attribute(AndroidArtifacts.ARTIFACT_TYPE, artifactType.type)
      artifactType.getAttributes { type, name -> objectFactory.named(type, name) }.addAttributesToContainer(container)
    }

    return runtimeClasspath.incoming
      .artifactView { config: ArtifactView.ViewConfiguration ->
        config.attributes(attributesAction)
      }
      .files
  }

  fun getHostRuntimeClasspathArtifacts(artifactType: AndroidArtifacts.ArtifactType): FileCollection {
    val attributesAction = Action { container: AttributeContainer ->
      container.attribute(AndroidArtifacts.ARTIFACT_TYPE, artifactType.type)
      artifactType.getAttributes { type, name -> objectFactory.named(type, name) }.addAttributesToContainer(container)
    }

    return hostRuntimeClasspath.incoming
      .artifactView { config: ArtifactView.ViewConfiguration ->
        config.attributes(attributesAction)
      }
      .files
  }

  fun getCompileClasspathArtifacts(artifactType: AndroidArtifacts.ArtifactType): FileCollection {
    val attributesAction = Action { container: AttributeContainer ->
      container.attribute(AndroidArtifacts.ARTIFACT_TYPE, artifactType.type)
      artifactType.getAttributes { type, name -> objectFactory.named(type, name) }.addAttributesToContainer(container)
    }

    return compileClasspath.incoming
      .artifactView { config: ArtifactView.ViewConfiguration ->
        config.attributes(attributesAction)
      }
      .files
  }

  private fun getConfiguration(configType: ConsumedConfigType): Configuration =
    when (configType) {
      ConsumedConfigType.COMPILE_CLASSPATH -> compileClasspath
      ConsumedConfigType.RUNTIME_CLASSPATH -> runtimeClasspath
      else -> throw RuntimeException("Unsupported ConsumedConfigType value: $configType")
    }

  fun getArtifactCollectionForToolingModel(
    configType: ConsumedConfigType,
    scope: ArtifactScope,
    artifactType: AndroidArtifacts.ArtifactType,
    additionalFilter: ((ComponentIdentifier) -> Boolean)? = null,
  ): ArtifactCollection =
    VariantDependencies.getArtifactCollection(
      objectFactory = objectFactory,
      projectOptions = projectOptions,
      configuration = getConfiguration(configType),
      scope = scope,
      artifactType = artifactType,
      additionalFilter = additionalFilter,
    )

  fun getArtifactCollection(
    configType: ConsumedConfigType,
    artifactType: AndroidArtifacts.ArtifactType,
    configurationFactory: (Configuration) -> Configuration = { it },
  ): ArtifactCollection {
    val configuration = configurationFactory(getConfiguration(configType))
    val attributesAction = Action { container: AttributeContainer ->
      container.attribute(AndroidArtifacts.ARTIFACT_TYPE, artifactType.type)
      artifactType.getAttributes { type, name -> objectFactory.named(type, name) }.addAttributesToContainer(container)
    }

    return configuration.incoming
      .artifactView { config: ArtifactView.ViewConfiguration ->
        config.attributes(attributesAction)
      }
      .artifacts
  }

  override fun getResolutionResult(configType: ConsumedConfigType): ResolutionResult =
    getConfiguration(configType).incoming.resolutionResult

  override fun getAdditionalArtifacts(
    configType: AndroidArtifacts.ConsumedConfigType,
    type: AdditionalArtifactType,
  ): ArtifactCollection =
    VariantDependencies.getAdditionalArtifacts(
      objectFactory = objectFactory,
      configuration = getConfiguration(configType),
      type = type,
    )
}
