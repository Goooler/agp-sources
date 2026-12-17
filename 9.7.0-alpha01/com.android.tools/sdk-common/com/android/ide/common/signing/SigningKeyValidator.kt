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
