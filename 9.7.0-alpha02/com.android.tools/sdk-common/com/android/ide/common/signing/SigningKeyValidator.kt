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
package com.android.ide.common.signing

import java.security.PublicKey
import java.security.cert.X509Certificate
import java.security.interfaces.DSAKey
import java.security.interfaces.ECKey
import java.security.interfaces.RSAKey
import javax.security.auth.x500.X500Principal

/**
 * Validates Android app signing keys against minimum cryptographic strength recommendations.
 *
 * Flags RSA keys smaller than [MIN_RSA_KEY_SIZE_BITS] bits, EC keys smaller than [MIN_EC_KEY_SIZE_BITS] bits, and all DSA keys as weak.
 */
object SigningKeyValidator {

  const val MIN_RSA_KEY_SIZE_BITS = 2048
  const val RECOMMENDED_RSA_KEY_SIZE_BITS = 4096
  const val MIN_EC_KEY_SIZE_BITS = 256
  const val APP_SIGNING_DOCS_URL = "https://developer.android.com/studio/publish/app-signing"
  // Match both RFC 2253 order (keytool-generated debug keystores) and the reversed RDN order
  // produced by KeystoreHelper.createDebugStore via BouncyCastle X500Name(String).
  private val DEBUG_CERTIFICATE_PRINCIPALS =
    setOf(
      X500Principal(KeystoreHelper.CERTIFICATE_DESC),
      X500Principal(KeystoreHelper.CERTIFICATE_DESC.split(",").reversed().joinToString(",")),
    )

  data class ValidationResult(
    val algorithm: String,
    val keySizeBits: Int?,
    val isWeak: Boolean,
    val reason: String?,
    val warningMessage: String?,
  ) {
    val isStrong: Boolean
      get() = !isWeak

    /** Human-readable key description, e.g. `RSA (1024 bits)` or `DSA`. */
    fun keyDescription(): String = if (keySizeBits != null) "$algorithm ($keySizeBits bits)" else algorithm
  }

  @JvmStatic fun validate(certificateInfo: CertificateInfo): ValidationResult = validate(certificateInfo.certificate)

  @JvmStatic fun validate(certificate: X509Certificate): ValidationResult = validate(certificate.publicKey)

  @JvmStatic
  fun validate(publicKey: PublicKey): ValidationResult {
    val rawAlgorithm = publicKey.algorithm.orEmpty()
    return when {
      publicKey is RSAKey || rawAlgorithm.equals("RSA", ignoreCase = true) -> {
        val bits = (publicKey as? RSAKey)?.modulus?.bitLength()
        if (bits != null && bits < MIN_RSA_KEY_SIZE_BITS) {
          val reason = "RSA key size ($bits bits) is below the minimum recommended $MIN_RSA_KEY_SIZE_BITS bits."
          weakResult("RSA", bits, reason)
        } else {
          strongResult("RSA", bits)
        }
      }
      publicKey is ECKey || rawAlgorithm.equals("EC", ignoreCase = true) || rawAlgorithm.equals("ECDSA", ignoreCase = true) -> {
        val ecParams = (publicKey as? ECKey)?.params
        val bits = ecParams?.order?.bitLength() ?: ecParams?.curve?.field?.fieldSize
        if (bits != null && bits < MIN_EC_KEY_SIZE_BITS) {
          val reason = "EC key size ($bits bits) is below the minimum recommended $MIN_EC_KEY_SIZE_BITS bits."
          weakResult("EC", bits, reason)
        } else {
          strongResult("EC", bits)
        }
      }
      publicKey is DSAKey || rawAlgorithm.equals("DSA", ignoreCase = true) -> {
        val bits = (publicKey as? DSAKey)?.params?.p?.bitLength()
        val reason = "DSA signing keys are deprecated and considered weak."
        weakResult("DSA", bits, reason)
      }
      else -> {
        strongResult(rawAlgorithm.ifEmpty { "Unknown" }, null)
      }
    }
  }

  /** Returns `true` if [certificate] has the standard Android debug certificate subject DN ([KeystoreHelper.CERTIFICATE_DESC]). */
  @JvmStatic
  fun isDebugCertificate(certificate: X509Certificate): Boolean = certificate.subjectX500Principal in DEBUG_CERTIFICATE_PRINCIPALS

  /**
   * Validates [certificateInfo] and returns a formatted actionable warning if the signing key is weak, or `null` if it meets strength
   * recommendations or is the standard Android debug certificate ([KeystoreHelper.CERTIFICATE_DESC]).
   */
  @JvmStatic
  @JvmOverloads
  fun validateAndFormatWarning(
    certificateInfo: CertificateInfo,
    signingConfigName: String? = null,
    keyAlias: String? = null,
    suppressOptionName: String? = null,
  ): String? = validateAndFormatWarning(certificateInfo.certificate, signingConfigName, keyAlias, suppressOptionName)

  /**
   * Validates [certificate] and returns a formatted actionable warning if the signing key is weak, or `null` if it meets strength
   * recommendations or is the standard Android debug certificate ([KeystoreHelper.CERTIFICATE_DESC]).
   */
  @JvmStatic
  @JvmOverloads
  fun validateAndFormatWarning(
    certificate: X509Certificate,
    signingConfigName: String? = null,
    keyAlias: String? = null,
    suppressOptionName: String? = null,
  ): String? {
    if (isDebugCertificate(certificate)) {
      return null
    }
    return validateAndFormatWarning(certificate.publicKey, signingConfigName, keyAlias, suppressOptionName)
  }

  /**
   * Validates [publicKey] and returns a formatted actionable warning if the signing key is weak, or `null` if it meets strength
   * recommendations.
   */
  @JvmStatic
  @JvmOverloads
  fun validateAndFormatWarning(
    publicKey: PublicKey,
    signingConfigName: String? = null,
    keyAlias: String? = null,
    suppressOptionName: String? = null,
  ): String? {
    val result = validate(publicKey)
    if (!result.isWeak) {
      return null
    }
    return formatWarningMessage(result, signingConfigName, keyAlias, suppressOptionName)
  }

  /** Formats a concise single-line warning suitable for tabular reports such as `signingReport`. */
  @JvmStatic
  fun formatShortWarning(result: ValidationResult): String {
    require(result.isWeak) { "Cannot format weak signing key warning for a non-weak key: ${result.keyDescription()}" }
    return "${result.reason} See $APP_SIGNING_DOCS_URL"
  }

  /** Formats a multi-line actionable warning message for a weak signing key [result]. */
  @JvmStatic
  @JvmOverloads
  fun formatWarningMessage(
    result: ValidationResult,
    signingConfigName: String? = null,
    keyAlias: String? = null,
    suppressOptionName: String? = null,
  ): String {
    require(result.isWeak) { "Cannot format weak signing key warning for a non-weak key: ${result.keyDescription()}" }
    val keyDescription = result.keyDescription()
    val header =
      when {
        !signingConfigName.isNullOrBlank() && !keyAlias.isNullOrBlank() ->
          "Signing config '$signingConfigName' (key alias '$keyAlias') uses a weak $keyDescription signing key."
        !keyAlias.isNullOrBlank() -> "Signing key alias '$keyAlias' uses a weak $keyDescription signing key."
        !signingConfigName.isNullOrBlank() -> "Signing config '$signingConfigName' uses a weak $keyDescription signing key."
        else -> "Weak $keyDescription signing key detected."
      }
    val reasonLine =
      if (result.algorithm == "DSA") {
        "DSA signing keys are deprecated by NIST and not recommended for Android app signing " +
          "(Google Play App Signing requires RSA keys of at least $MIN_RSA_KEY_SIZE_BITS bits)."
      } else {
        result.reason
      }
    return buildString {
      appendLine(header)
      appendLine(reasonLine)
      appendLine("To generate a stronger signing key:")
      appendLine("  - In Android Studio: Build > Generate Signed App Bundle or APK > Create new...")
      appendLine("  - From the command line:")
      appendLine(
        "      keytool -genkeypair -v -keystore <keystore.jks> -keyalg RSA -keysize $RECOMMENDED_RSA_KEY_SIZE_BITS -validity 10000 -alias <alias>"
      )
      appendLine("Migration note:")
      appendLine("  - For already-published apps using Play App Signing, request an upload key reset or upgrade via Google Play Console.")
      appendLine(
        "  - For self-managed signing keys, use APK Signature Scheme v3/v3.1 key rotation rather than directly replacing the key, or existing users will be unable to update the app."
      )
      append("For more information, see $APP_SIGNING_DOCS_URL")
      if (!suppressOptionName.isNullOrBlank()) {
        appendLine()
        append("To suppress this warning, set $suppressOptionName=true in gradle.properties.")
      }
    }
  }

  private fun strongResult(algorithm: String, keySizeBits: Int?): ValidationResult =
    ValidationResult(
      algorithm = algorithm,
      keySizeBits = keySizeBits,
      isWeak = false,
      reason = null,
      warningMessage = null,
    )

  private fun weakResult(algorithm: String, keySizeBits: Int?, reason: String): ValidationResult {
    val description = if (keySizeBits != null) "$algorithm ($keySizeBits bits)" else algorithm
    val warningMessage =
      "The selected signing key uses $description, which is cryptographically weak. $reason " +
        "For new apps, create a stronger key (for example, RSA $RECOMMENDED_RSA_KEY_SIZE_BITS-bit). " +
        "If this app is already published, use Play App Signing (upload key reset or app signing key upgrade) " +
        "or APK Signature Scheme v3/v3.1 key rotation to migrate safely without breaking app updates. " +
        "Learn more: $APP_SIGNING_DOCS_URL"
    return ValidationResult(
      algorithm = algorithm,
      keySizeBits = keySizeBits,
      isWeak = true,
      reason = reason,
      warningMessage = warningMessage,
    )
  }
}
