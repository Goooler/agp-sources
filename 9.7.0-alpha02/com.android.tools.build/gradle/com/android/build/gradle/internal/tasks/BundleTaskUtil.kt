/*
 * Copyright (C) 2018 The Android Open Source Project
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

@file:JvmName("BundleTaskUtil")

package com.android.build.gradle.internal.tasks

import com.android.build.gradle.internal.signing.SigningConfigData
import com.android.build.gradle.options.BooleanOption
import com.android.ide.common.blame.Message
import com.android.ide.common.blame.MessageReceiver
import com.android.ide.common.signing.SigningKeyValidator
import com.android.tools.build.bundletool.commands.AddTransparencyCommand
import com.android.tools.build.bundletool.commands.BuildApksCommand
import com.android.tools.build.bundletool.commands.BuildSdkApksCommand
import com.android.tools.build.bundletool.model.Password
import com.android.tools.build.bundletool.model.SignerConfig
import com.android.tools.build.bundletool.model.SigningConfiguration
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Optional
import org.gradle.api.logging.Logging

private fun toPassword(password: String?): Optional<Password> =
  Optional.ofNullable(password?.let { Password { KeyStore.PasswordProtection(it.toCharArray()) } })

internal fun BuildApksCommand.Builder.setSigningConfiguration(
  keystoreFile: File?,
  keystorePassword: String?,
  keyAlias: String?,
  keyPassword: String?,
  signingConfigName: String? = null,
  suppressWeakSigningKeyWarning: Boolean = false,
  messageReceiver: MessageReceiver? = null,
): BuildApksCommand.Builder {
  if (keystoreFile == null) {
    return this
  }
  val signingConfiguration =
    createSigningConfiguration(
      keystoreFile = keystoreFile,
      keystorePassword = keystorePassword,
      keyAlias = keyAlias,
      keyPassword = keyPassword,
    )
  validateSigningKey(
    certificate = signingConfiguration.signerConfig.certificates.firstOrNull(),
    signingConfigName = signingConfigName,
    keyAlias = keyAlias,
    suppressWeakSigningKeyWarning = suppressWeakSigningKeyWarning,
    messageReceiver = messageReceiver,
  )
  setSigningConfiguration(signingConfiguration)
  return this
}

internal fun BuildSdkApksCommand.Builder.setSigningConfiguration(
  signingConfig: SigningConfigData,
  suppressWeakSigningKeyWarning: Boolean = false,
  messageReceiver: MessageReceiver? = null,
): BuildSdkApksCommand.Builder =
  signingConfig.storeFile?.let { storeFile ->
    val signingConfiguration =
      createSigningConfiguration(
        keystoreFile = storeFile,
        keystorePassword = signingConfig.storePassword,
        keyAlias = signingConfig.keyAlias,
        keyPassword = signingConfig.keyPassword,
      )
    validateSigningKey(
      certificate = signingConfiguration.signerConfig.certificates.firstOrNull(),
      signingConfigName = signingConfig.name,
      keyAlias = signingConfig.keyAlias,
      suppressWeakSigningKeyWarning = suppressWeakSigningKeyWarning,
      messageReceiver = messageReceiver,
    )
    setSigningConfiguration(signingConfiguration)
  } ?: this

internal fun createSigningConfiguration(keystoreFile: File, keystorePassword: String?, keyAlias: String?, keyPassword: String?) =
  SigningConfiguration.extractFromKeystore(keystoreFile.toPath(), keyAlias, toPassword(keystorePassword), toPassword(keyPassword))

internal fun AddTransparencyCommand.Builder.setSignerConfig(
  signingConfig: SigningConfigData,
  signingConfigName: String? = signingConfig.name,
  suppressWeakSigningKeyWarning: Boolean = false,
  messageReceiver: MessageReceiver? = null,
): AddTransparencyCommand.Builder {
  val signerConfig =
    SignerConfig.extractFromKeystore(
      signingConfig.storeFile?.toPath(),
      signingConfig.keyAlias,
      toPassword(signingConfig.storePassword),
      toPassword(signingConfig.keyPassword),
    )
  validateSigningKey(
    certificate = signerConfig.certificates.firstOrNull(),
    signingConfigName = signingConfigName,
    keyAlias = signingConfig.keyAlias,
    suppressWeakSigningKeyWarning = suppressWeakSigningKeyWarning,
    messageReceiver = messageReceiver,
  )
  setSignerConfig(signerConfig)
  return this
}

private fun validateSigningKey(
  certificate: X509Certificate?,
  signingConfigName: String?,
  keyAlias: String?,
  suppressWeakSigningKeyWarning: Boolean,
  messageReceiver: MessageReceiver?,
) {
  if (suppressWeakSigningKeyWarning || certificate == null) {
    return
  }
  val warning =
    SigningKeyValidator.validateAndFormatWarning(
      certificate,
      signingConfigName,
      keyAlias,
      BooleanOption.SUPPRESS_WEAK_SIGNING_KEY_WARNING.propertyName,
    ) ?: return
  if (messageReceiver != null) {
    messageReceiver.receiveMessage(Message(Message.Kind.WARNING, warning))
  } else {
    Logging.getLogger("BundleTaskUtil").warn("WARNING: $warning")
  }
}

internal fun createSigningConfig(signingConfig: SigningConfigData): SigningConfiguration? {
  return SigningConfiguration.extractFromKeystore(
    signingConfig.storeFile?.toPath(),
    signingConfig.keyAlias,
    toPassword(signingConfig.storePassword),
    toPassword(signingConfig.keyPassword),
  )
}
