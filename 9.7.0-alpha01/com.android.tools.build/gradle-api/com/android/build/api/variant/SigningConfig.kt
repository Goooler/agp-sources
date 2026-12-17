/*
 * Copyright (C) 2020 The Android Open Source Project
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

package com.android.build.api.variant

import org.gradle.api.Incubating
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider

/** Defines a variant's signing config. */
interface SigningConfig {
  /** Sets the [com.android.build.api.dsl.SigningConfig] with information on how to retrieve the signing configuration. */
  @Deprecated(message = "Use from(SigningConfig) instead", replaceWith = ReplaceWith("from(signingConfig)"))
  @Incubating
  fun setConfig(signingConfig: com.android.build.api.dsl.SigningConfig)

  /** Sets the [com.android.build.api.dsl.SigningConfig] with information on how to retrieve the signing configuration. */
  @Incubating fun from(signingConfig: com.android.build.api.dsl.SigningConfig)

  /**
   * Sets the [com.android.build.api.variant.SigningConfigInfo] provider with information on how to retrieve the signing configuration
   * lazily.
   */
  @Incubating fun from(provider: Provider<SigningConfigInfo>)

  /**
   * Public signing certificate information for the variant's output, or an absent provider if no signing configuration is set (incomplete
   * DSL signing configurations and [from] providers that produce no value fail signing validation at execution time).
   *
   * Wire this provider into a task property annotated with [org.gradle.api.tasks.Input] (not [org.gradle.api.tasks.Nested], which does not
   * propagate implicit task dependencies such as signing validation) rather than querying it during configuration; reads before project
   * configuration completes are rejected so that later [from] overrides and signing validation run first and configuration cache
   * compatibility is preserved. This provider does not expose private keys or keystore passwords.
   */
  @get:Incubating val certificate: Provider<SigningCertificate>

  /**
   * Enable signing using JAR Signature Scheme (aka v1 signing).
   *
   * See [Signing Your Applications](http://developer.android.com/tools/publishing/app-signing.html)
   *
   * This property will override any value set using the corresponding DSL.
   */
  val enableV1Signing: Property<Boolean>

  /**
   * Enable signing using APK Signature Scheme v2 (aka v2 signing).
   *
   * See [Signing Your Applications](http://developer.android.com/tools/publishing/app-signing.html)
   *
   * This property will override any value set using the corresponding DSL.
   */
  val enableV2Signing: Property<Boolean>

  /**
   * Enable signing using APK Signature Scheme v3 (aka v3 signing).
   *
   * See [APK Signature Scheme v3](https://source.android.com/security/apksigning/v3)
   *
   * This property will override any value set using the corresponding DSL.
   */
  val enableV3Signing: Property<Boolean>

  /**
   * Enable signing using APK Signature Scheme v4 (aka v4 signing).
   *
   * This property will override any value set using the corresponding DSL.
   */
  val enableV4Signing: Property<Boolean>
}
