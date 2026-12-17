/*
 * Copyright (C) 2026 The Android Open Source Project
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

import java.io.Serializable
import org.gradle.api.Incubating

/**
 * Public signing certificate information for a variant's signing configuration.
 *
 * See [SigningConfig.certificate] for task-input wiring requirements. This interface does not expose private keys or keystore passwords,
 * and is not intended to be implemented by third-party plugins or build scripts.
 */
@Incubating
interface SigningCertificate : Serializable {

  /**
   * Each access returns a new copy of the DER-encoded leaf X.509 certificate used to sign the variant's output (excluding any certificate
   * chain or APK Signature Scheme v3 rotation lineage).
   */
  @get:Incubating val encoded: ByteArray
}
