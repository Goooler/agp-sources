/*
 * Copyright (C) 2016 The Android Open Source Project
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

package com.android.apksig;

import static com.android.apksig.apk.ApkUtils.SOURCE_STAMP_CERTIFICATE_HASH_ZIP_ENTRY_NAME;
import static com.android.apksig.apk.ApkUtils.computeSha256DigestBytes;
import static com.android.apksig.apk.ApkUtils.getTargetSandboxVersionFromBinaryAndroidManifest;
import static com.android.apksig.apk.ApkUtils.getTargetSdkVersionFromBinaryAndroidManifest;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V31;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V32;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V4;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_JAR_SIGNATURE_SCHEME;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_SOURCE_STAMP;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.toHex;
import static com.android.apksig.internal.apk.v1.V1SchemeConstants.MANIFEST_ENTRY_NAME;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.MIN_SDK_WITH_V31_SUPPORT;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.MIN_SDK_WITH_V32_SUPPORT;

import com.android.apksig.ApkVerifier.Result.V2SchemeSignerInfo;
import com.android.apksig.ApkVerifier.Result.V3SchemeSignerInfo;
import com.android.apksig.SigningCertificateLineage.SignerConfig;
import com.android.apksig.apk.ApkFormatException;
import com.android.apksig.apk.ApkUtils;
import com.android.apksig.internal.apk.ApkSigResult;
import com.android.apksig.internal.apk.ApkSignerInfo;
import com.android.apksig.internal.apk.ApkSigningBlockUtils;
import com.android.apksig.internal.apk.ApkSigningBlockUtils.Result.SignerInfo.ContentDigest;
import com.android.apksig.internal.apk.ContentDigestAlgorithm;
import com.android.apksig.internal.apk.SignatureAlgorithm;
import com.android.apksig.internal.apk.SignatureInfo;
import com.android.apksig.internal.apk.SignatureNotFoundException;
import com.android.apksig.internal.apk.stamp.SourceStampConstants;
import com.android.apksig.internal.apk.stamp.V2SourceStampVerifier;
import com.android.apksig.internal.apk.v1.V1SchemeVerifier;
import com.android.apksig.internal.apk.v2.V2SchemeConstants;
import com.android.apksig.internal.apk.v2.V2SchemeVerifier;
import com.android.apksig.internal.apk.v3.V3SchemeConstants;
import com.android.apksig.internal.apk.v3.V3SchemeVerifier;
import com.android.apksig.internal.apk.v4.V4ExtensionRegion;
import com.android.apksig.internal.apk.v4.V4SchemeVerifier;
import com.android.apksig.internal.util.AndroidSdkVersion;
import com.android.apksig.internal.zip.CentralDirectoryRecord;
import com.android.apksig.internal.zip.LocalFileRecord;
import com.android.apksig.util.DataSource;
import com.android.apksig.util.DataSources;
import com.android.apksig.util.RunnablesExecutor;
import com.android.apksig.zip.ZipFormatException;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SignatureException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * APK signature verifier which mimics the behavior of the Android platform.
 *
 * <p>The verifier is designed to closely mimic the behavior of Android platforms. This is to enable
 * the verifier to be used for checking whether an APK's signatures are expected to verify on
 * Android.
 *
 * <p>Use {@link Builder} to obtain instances of this verifier.
 *
 * @see <a href="https://source.android.com/security/apksigning/index.html">Application Signing</a>
 */
public class ApkVerifier {

    private static final Set<Issue> LINEAGE_RELATED_ISSUES = new HashSet<>(Arrays.asList(
        Issue.V3_SIG_MALFORMED_LINEAGE, Issue.V3_INCONSISTENT_LINEAGES,
        Issue.V3_SIG_POR_DID_NOT_VERIFY, Issue.V3_SIG_POR_CERT_MISMATCH));

    private static final Map<Integer, String> SUPPORTED_APK_SIG_SCHEME_NAMES =
            loadSupportedApkSigSchemeNames();

    private static Map<Integer, String> loadSupportedApkSigSchemeNames() {
        Map<Integer, String> supportedMap = new HashMap<>(2);
        supportedMap.put(
                ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2, "APK Signature Scheme v2");
        supportedMap.put(
                ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3, "APK Signature Scheme v3");
        return supportedMap;
    }

    private final File mApkFile;
    private final DataSource mApkDataSource;
    private final File mV4SignatureFile;

    private final Integer mMinSdkVersion;
    private final int mMaxSdkVersion;
    private final boolean mVerifyAllSignatures;

    private ApkVerifier(
            File apkFile,
            DataSource apkDataSource,
            File v4SignatureFile,
            Integer minSdkVersion,
            int maxSdkVersion,
            boolean verifyAllSignatures) {
        mApkFile = apkFile;
        mApkDataSource = apkDataSource;
        mV4SignatureFile = v4SignatureFile;
        mMinSdkVersion = minSdkVersion;
        mMaxSdkVersion = maxSdkVersion;
        mVerifyAllSignatures = verifyAllSignatures;
    }

    /**
     * Verifies the APK's signatures and returns the result of verification. The APK can be
     * considered verified iff the result's {@link Result#isVerified()} returns {@code true}.
     * The verification result also includes errors, warnings, and information about signers such
     * as their signing certificates.
     *
     * <p>Verification succeeds iff the APK's signature is expected to verify on all Android
     * platform versions specified via the {@link Builder}. If the APK's signature is expected to
     * not verify on any of the specified platform versions, this method returns a result with one
     * or more errors and whose {@link Result#isVerified()} returns {@code false}, or this method
     * throws an exception.
     *
     * @throws IOException              if an I/O error is encountered while reading the APK
     * @throws ApkFormatException       if the APK is malformed
     * @throws NoSuchAlgorithmException if the APK's signatures cannot be verified because a
     *                                  required cryptographic algorithm implementation is missing
     * @throws IllegalStateException    if this verifier's configuration is missing required
     *                                  information.
     */
    public Result verify() throws IOException, ApkFormatException, NoSuchAlgorithmException,
            IllegalStateException {
        Closeable in = null;
        try {
            DataSource apk;
            if (mApkDataSource != null) {
                apk = mApkDataSource;
            } else if (mApkFile != null) {
                RandomAccessFile f = new RandomAccessFile(mApkFile, "r");
                in = f;
                apk = DataSources.asDataSource(f, 0, f.length());
            } else {
                throw new IllegalStateException("APK not provided");
            }
            return verify(apk);
        } finally {
            if (in != null) {
                in.close();
            }
        }
    }

    /**
     * Verifies the APK's signatures and returns the result of verification. The APK can be
     * considered verified iff the result's {@link Result#isVerified()} returns {@code true}.
     * The verification result also includes errors, warnings, and information about signers.
     *
     * @param apk APK file contents
     * @throws IOException              if an I/O error is encountered while reading the APK
     * @throws ApkFormatException       if the APK is malformed
     * @throws NoSuchAlgorithmException if the APK's signatures cannot be verified because a
     *                                  required cryptographic algorithm implementation is missing
     */
    private Result verify(DataSource apk)
            throws IOException, ApkFormatException, NoSuchAlgorithmException {
        int maxSdkVersion = mMaxSdkVersion;

        ApkUtils.ZipSections zipSections;
        try {
            zipSections = ApkUtils.findZipSections(apk);
        } catch (ZipFormatException e) {
            throw new ApkFormatException("Malformed APK: not a ZIP archive", e);
        }

        ByteBuffer androidManifest = null;

        int minSdkVersion = verifyAndGetMinSdkVersion(apk, zipSections);

        Result result = new Result();
        Map<Integer, Map<ContentDigestAlgorithm, byte[]>> signatureSchemeApkContentDigests =
                new HashMap<>();

        // The SUPPORTED_APK_SIG_SCHEME_NAMES contains the mapping from version number to scheme
        // name, but the verifiers use this parameter as the schemes supported by the target SDK
        // range. Since the code below skips signature verification based on max SDK the mapping of
        // supported schemes needs to be modified to ensure the verifiers do not report a stripped
        // signature for an SDK range that does not support that signature version. For instance an
        // APK with V1, V2, and V3 signatures and a max SDK of O would skip the V3 signature
        // verification, but the SUPPORTED_APK_SIG_SCHEME_NAMES contains version 3, so when the V2
        // verification is performed it would see the stripping protection attribute, see that V3
        // is in the list of supported signatures, and report a stripped signature.
        Map<Integer, String> supportedSchemeNames = getSupportedSchemeNames(maxSdkVersion);

        // Android N and newer attempts to verify APKs using the APK Signing Block, which can
        // include v2 and/or v3 signatures.  If none is found, it falls back to JAR signature
        // verification. If the signature is found but does not verify, the APK is rejected.
        Set<Integer> foundApkSigSchemeIds = new HashSet<>(2);
        if (maxSdkVersion >= AndroidSdkVersion.N) {
            RunnablesExecutor executor = RunnablesExecutor.SINGLE_THREADED;
            int v32HybridMinSdkVersion = 0;
            int v32HybridMaxSdkVersion = 0;
            if (mVerifyAllSignatures || maxSdkVersion >= MIN_SDK_WITH_V32_SUPPORT) {
                try {
                    ApkSigningBlockUtils.Result v32Result =
                            new V3SchemeVerifier.Builder(
                                            apk,
                                            zipSections,
                                            Math.max(minSdkVersion, MIN_SDK_WITH_V32_SUPPORT),
                                            maxSdkVersion)
                                    .setRunnablesExecutor(executor)
                                    .setBlockId(V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID)
                                    .build()
                                    .verify();
                    foundApkSigSchemeIds.add(VERSION_APK_SIGNATURE_SCHEME_V32);
                    result.mergeFrom(v32Result);
                    signatureSchemeApkContentDigests.put(
                            VERSION_APK_SIGNATURE_SCHEME_V32,
                            getApkContentDigestsFromSigningSchemeResult(v32Result));
                    // If a v3.2 hybrid signer was successfully verified from the APK, then get the
                    // min SDK version for the block to verify the stripping protection in the
                    // subsequent V3 checks.
                    Result.V32SchemeSignerInfo v32Signers = result.getV32SchemeSigner();
                    if (v32Signers != null) {
                        v32HybridMinSdkVersion = v32Signers.getPqcSignerInfo().getMinSdkVersion();
                        v32HybridMaxSdkVersion = v32Signers.getPqcSignerInfo().getMaxSdkVersion();
                    }
                } catch (ApkSigningBlockUtils.SignatureNotFoundException ignored) {
                    // v3.2 signature not required
                }
                if (result.containsErrors()) {
                    return result;
                }
            }
            // Android T and newer attempts to verify APKs using APK Signature Scheme V3.1. v3.0
            // also includes stripping protection for the minimum SDK version on which the rotated
            // signing key should be used.
            int v31RotationMinSdkVersion = 0;
            if (mVerifyAllSignatures || maxSdkVersion >= MIN_SDK_WITH_V31_SUPPORT) {
                try {
                    V3SchemeVerifier.Builder builder =
                            new V3SchemeVerifier.Builder(
                                            apk,
                                            zipSections,
                                            Math.max(minSdkVersion, MIN_SDK_WITH_V31_SUPPORT),
                                            maxSdkVersion)
                                    .setRunnablesExecutor(executor)
                                    .setBlockId(
                                            V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID);
                    if (v32HybridMinSdkVersion > 0) {
                        builder.setHybridMinSdkVersion(v32HybridMinSdkVersion);
                    }
                    if (v32HybridMaxSdkVersion > 0) {
                        builder.setHybridMaxSdkVersion(v32HybridMaxSdkVersion);
                    }
                    ApkSigningBlockUtils.Result v31Result = builder.build().verify();
                    foundApkSigSchemeIds.add(VERSION_APK_SIGNATURE_SCHEME_V31);
                    v31RotationMinSdkVersion =
                            v31Result.signers.stream()
                                    .mapToInt(signer -> signer.minSdkVersion)
                                    .min()
                                    .orElse(0);
                    result.mergeFrom(v31Result);
                    signatureSchemeApkContentDigests.put(
                            VERSION_APK_SIGNATURE_SCHEME_V31,
                            getApkContentDigestsFromSigningSchemeResult(v31Result));
                } catch (ApkSigningBlockUtils.SignatureNotFoundException ignored) {
                    // v3.1 signature not required
                }
                if (result.containsErrors()) {
                    return result;
                }
            }
            // Android P and newer attempts to verify APKs using APK Signature Scheme v3; since a
            // V3.1 block should only be written with a V3.0 block, always perform the V3.0 check
            // if the minSdkVersion supports V3.0.
            if (mVerifyAllSignatures || maxSdkVersion >= AndroidSdkVersion.P) {
                try {
                    V3SchemeVerifier.Builder builder = new V3SchemeVerifier.Builder(apk,
                            zipSections, Math.max(minSdkVersion, AndroidSdkVersion.P),
                            maxSdkVersion)
                            .setRunnablesExecutor(executor)
                            .setBlockId(V3SchemeConstants.APK_SIGNATURE_SCHEME_V3_BLOCK_ID);
                    if (v32HybridMinSdkVersion > 0) {
                        builder.setHybridMinSdkVersion(v32HybridMinSdkVersion);
                    }
                    if (v32HybridMaxSdkVersion > 0) {
                        builder.setHybridMaxSdkVersion(v32HybridMaxSdkVersion);
                    }
                    if (v31RotationMinSdkVersion > 0) {
                        builder.setRotationMinSdkVersion(v31RotationMinSdkVersion);
                    }
                    ApkSigningBlockUtils.Result v3Result = builder.build().verify();
                    foundApkSigSchemeIds.add(ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3);
                    result.mergeFrom(v3Result);
                    signatureSchemeApkContentDigests.put(
                            ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3,
                            getApkContentDigestsFromSigningSchemeResult(v3Result));
                } catch (ApkSigningBlockUtils.SignatureNotFoundException ignored) {
                    // v3 signature not required unless a v3.1 signature was found as a v3.1
                    // signature is intended to support key rotation on T+ with the v3 signature
                    // containing the original signing key.
                    if (foundApkSigSchemeIds.contains(
                            VERSION_APK_SIGNATURE_SCHEME_V31)) {
                        result.addError(Issue.V31_BLOCK_FOUND_WITHOUT_V3_BLOCK);
                    }
                }
                if (result.containsErrors()) {
                    return result;
                }
            }

            // Attempt to verify the APK using v2 signing if necessary. Platforms prior to Android P
            // ignore APK Signature Scheme v3 signatures and always attempt to verify either JAR or
            // APK Signature Scheme v2 signatures.  Android P onwards verifies v2 signatures only if
            // no APK Signature Scheme v3 (or newer scheme) signatures were found.
            if (mVerifyAllSignatures
                    || minSdkVersion < AndroidSdkVersion.P
                    || !isAnySignatureSchemeSupportedForMinSdkVersion(
                            foundApkSigSchemeIds, minSdkVersion)) {
                try {
                    ApkSigningBlockUtils.Result v2Result =
                            V2SchemeVerifier.verify(
                                    executor,
                                    apk,
                                    zipSections,
                                    supportedSchemeNames,
                                    foundApkSigSchemeIds,
                                    Math.max(minSdkVersion, AndroidSdkVersion.N),
                                    maxSdkVersion);
                    foundApkSigSchemeIds.add(ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2);
                    result.mergeFrom(v2Result);
                    signatureSchemeApkContentDigests.put(
                            ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2,
                            getApkContentDigestsFromSigningSchemeResult(v2Result));
                } catch (ApkSigningBlockUtils.SignatureNotFoundException ignored) {
                    // v2 signature not required
                }
                if (result.containsErrors()) {
                    return result;
                }
            }

            // If v4 file is specified, use additional verification on it
            if (mV4SignatureFile != null) {
                final ApkSigningBlockUtils.Result v4Result =
                        V4SchemeVerifier.verify(apk, mV4SignatureFile);
                foundApkSigSchemeIds.add(
                        ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V4);
                result.mergeFrom(v4Result);
                if (result.containsErrors()) {
                    return result;
                }
            }
        }

        // Android O and newer requires that APKs targeting security sandbox version 2 and higher
        // are signed using APK Signature Scheme v2 or newer.
        if (maxSdkVersion >= AndroidSdkVersion.O) {
            if (androidManifest == null) {
                androidManifest = getAndroidManifestFromApk(apk, zipSections);
            }
            int targetSandboxVersion =
                    getTargetSandboxVersionFromBinaryAndroidManifest(androidManifest.slice());
            if (targetSandboxVersion > 1) {
                if (foundApkSigSchemeIds.isEmpty()) {
                    result.addError(
                            Issue.NO_SIG_FOR_TARGET_SANDBOX_VERSION,
                            targetSandboxVersion);
                }
            }
        }

        List<CentralDirectoryRecord> cdRecords =
                V1SchemeVerifier.parseZipCentralDirectory(apk, zipSections);

        boolean v1Required =
                (minSdkVersion < AndroidSdkVersion.N)
                        || !isAnySignatureSchemeSupportedForMinSdkVersion(
                                foundApkSigSchemeIds, minSdkVersion);

        // Attempt to verify the APK using JAR signing if necessary. Platforms prior to Android N
        // ignore APK Signature Scheme v2 signatures and always attempt to verify JAR signatures.
        // Android N onwards verifies JAR signatures only if no APK Signature Scheme v2 (or newer
        // scheme) signatures were found.
        if (mVerifyAllSignatures || v1Required) {
            V1SchemeVerifier.Result v1Result =
                    V1SchemeVerifier.verify(
                            apk,
                            zipSections,
                            supportedSchemeNames,
                            foundApkSigSchemeIds,
                            minSdkVersion,
                            maxSdkVersion);

            // Since v1 was initially the only supported signature scheme until SDK version 24, the
            // v1 verifier always adds an error to the result when the v1 scheme is missing instead
            // of throwing a SignatureNotFoundException; note that v1 is missing if either of the
            // expected errors are in the result.
            boolean v1Missing = false;
            if (mVerifyAllSignatures) {
                for (IssueWithParams error : v1Result.getErrors()) {
                    if (error.getIssue() == Issue.JAR_SIG_NO_SIGNATURES
                            || error.getIssue() == Issue.JAR_SIG_NO_MANIFEST) {
                        v1Missing = true;
                        break;
                    }
                }
            }
            if (v1Missing && !v1Required) {
                // If the v1 signature is missing but not required, then the caller only wanted
                // to verify all signatures present in the APK; since it won't cause signature
                // verification to fail on platform versions supported by the APK, do not merge
                // with the global result.
            } else {
                result.mergeFrom(v1Result);
                signatureSchemeApkContentDigests.put(
                        ApkSigningBlockUtils.VERSION_JAR_SIGNATURE_SCHEME,
                        getApkContentDigestFromV1SigningScheme(cdRecords, apk, zipSections));
            }
        }
        if (result.containsErrors()) {
            return result;
        }

        // Verify the SourceStamp, if found in the APK.
        try {
            CentralDirectoryRecord sourceStampCdRecord = null;
            for (CentralDirectoryRecord cdRecord : cdRecords) {
                if (SOURCE_STAMP_CERTIFICATE_HASH_ZIP_ENTRY_NAME.equals(
                        cdRecord.getName())) {
                    sourceStampCdRecord = cdRecord;
                    break;
                }
            }
            // If SourceStamp file is found inside the APK, there must be a SourceStamp
            // block in the APK signing block as well.
            if (sourceStampCdRecord != null) {
                byte[] sourceStampCertificateDigest =
                        LocalFileRecord.getUncompressedData(
                                apk,
                                sourceStampCdRecord,
                                zipSections.getZipCentralDirectoryOffset());
                ApkSigResult sourceStampResult =
                        V2SourceStampVerifier.verify(
                                apk,
                                zipSections,
                                sourceStampCertificateDigest,
                                signatureSchemeApkContentDigests,
                                Math.max(minSdkVersion, AndroidSdkVersion.R),
                                maxSdkVersion);
                result.mergeFrom(sourceStampResult);
            }
        } catch (SignatureNotFoundException ignored) {
            result.addWarning(Issue.SOURCE_STAMP_SIG_MISSING);
        } catch (ZipFormatException e) {
            throw new ApkFormatException("Failed to read APK", e);
        }
        if (result.containsErrors()) {
            return result;
        }

        // Check whether v1 and v2 scheme signer identifies match, provided both v1 and v2
        // signatures verified.
        if ((result.isVerifiedUsingV1Scheme()) && (result.isVerifiedUsingV2Scheme())) {
            ArrayList<Result.V1SchemeSignerInfo> v1Signers =
                    new ArrayList<>(result.getV1SchemeSigners());
            ArrayList<Result.V2SchemeSignerInfo> v2Signers =
                    new ArrayList<>(result.getV2SchemeSigners());
            ArrayList<ByteArray> v1SignerCerts = new ArrayList<>();
            ArrayList<ByteArray> v2SignerCerts = new ArrayList<>();
            for (Result.V1SchemeSignerInfo signer : v1Signers) {
                try {
                    v1SignerCerts.add(new ByteArray(signer.getCertificate().getEncoded()));
                } catch (CertificateEncodingException e) {
                    throw new IllegalStateException(
                            "Failed to encode JAR signer " + signer.getName() + " certs", e);
                }
            }
            for (Result.V2SchemeSignerInfo signer : v2Signers) {
                try {
                    v2SignerCerts.add(new ByteArray(signer.getCertificate().getEncoded()));
                } catch (CertificateEncodingException e) {
                    throw new IllegalStateException(
                            "Failed to encode APK Signature Scheme v2 signer (index: "
                                    + signer.getIndex() + ") certs",
                            e);
                }
            }

            for (int i = 0; i < v1SignerCerts.size(); i++) {
                ByteArray v1Cert = v1SignerCerts.get(i);
                if (!v2SignerCerts.contains(v1Cert)) {
                    Result.V1SchemeSignerInfo v1Signer = v1Signers.get(i);
                    v1Signer.addError(Issue.V2_SIG_MISSING);
                    break;
                }
            }
            for (int i = 0; i < v2SignerCerts.size(); i++) {
                ByteArray v2Cert = v2SignerCerts.get(i);
                if (!v1SignerCerts.contains(v2Cert)) {
                    Result.V2SchemeSignerInfo v2Signer = v2Signers.get(i);
                    v2Signer.addError(Issue.JAR_SIG_MISSING);
                    break;
                }
            }
        }

        // If there is a v3 scheme signer and an earlier scheme signer, make sure that there is a
        // match, or in the event of signing certificate rotation, that the v1/v2 scheme signer
        // matches the oldest signing certificate in the provided SigningCertificateLineage
        if (result.isVerifiedUsingV3Scheme()
                && (result.isVerifiedUsingV1Scheme() || result.isVerifiedUsingV2Scheme())) {
            SigningCertificateLineage lineage = result.getSigningCertificateLineage();
            X509Certificate oldSignerCert;
            if (result.isVerifiedUsingV1Scheme()) {
                List<Result.V1SchemeSignerInfo> v1Signers = result.getV1SchemeSigners();
                if (v1Signers.size() != 1) {
                    // APK Signature Scheme v3 only supports single-signers, error to sign with
                    // multiple and then only one
                    result.addError(Issue.V3_SIG_MULTIPLE_PAST_SIGNERS);
                }
                oldSignerCert = v1Signers.get(0).mCertChain.get(0);
            } else {
                List<Result.V2SchemeSignerInfo> v2Signers = result.getV2SchemeSigners();
                if (v2Signers.size() != 1) {
                    // APK Signature Scheme v3 only supports single-signers, error to sign with
                    // multiple and then only one
                    result.addError(Issue.V3_SIG_MULTIPLE_PAST_SIGNERS);
                }
                oldSignerCert = v2Signers.get(0).mCerts.get(0);
            }
            if (lineage == null) {
                // no signing certificate history with which to contend, just make sure that v3
                // matches previous versions
                List<Result.V3SchemeSignerInfo> v3Signers = result.getV3SchemeSigners();
                if (v3Signers.size() != 1) {
                    // multiple v3 signers should never exist without rotation history, since
                    // multiple signers implies a different signer for different platform versions
                    result.addError(Issue.V3_SIG_MULTIPLE_SIGNERS);
                }
                try {
                    if (!Arrays.equals(oldSignerCert.getEncoded(),
                            v3Signers.get(0).mCerts.get(0).getEncoded())) {
                        result.addError(Issue.V3_SIG_PAST_SIGNERS_MISMATCH);
                    }
                } catch (CertificateEncodingException e) {
                    // we just go the encoding for the v1/v2 certs above, so must be v3
                    throw new RuntimeException(
                            "Failed to encode APK Signature Scheme v3 signer cert", e);
                }
            } else {
                // we have some signing history, make sure that the root of the history is the same
                // as our v1/v2 signer
                try {
                    lineage = lineage.getSubLineage(oldSignerCert);
                    if (lineage.size() != 1) {
                        // the v1/v2 signer was found, but not at the root of the lineage
                        result.addError(Issue.V3_SIG_PAST_SIGNERS_MISMATCH);
                    }
                } catch (IllegalArgumentException e) {
                    // the v1/v2 signer was not found in the lineage
                    result.addError(Issue.V3_SIG_PAST_SIGNERS_MISMATCH);
                }
            }
        }

        // If there is a v4 scheme signer, make sure that their certificates match.
        // The apkDigest field in the v4 signature should match the selected v2/v3.
        if (result.isVerifiedUsingV4Scheme()) {
            if (result.getV4SchemeSigners().isEmpty() && result.getV42Entries().isEmpty()) {
                result.addError(Issue.V4_SIG_NO_SIGNATURES);
                return result;
            }
            checkV4AndV42Signers(minSdkVersion, maxSdkVersion, result);
        }

        // If the targetSdkVersion has a minimum required signature scheme version then verify
        // that the APK was signed with at least that version.
        try {
            if (androidManifest == null) {
                androidManifest = getAndroidManifestFromApk(apk, zipSections);
            }
        } catch (ApkFormatException e) {
            // If the manifest is not available then skip the minimum signature scheme requirement
            // to support bundle verification.
        }
        if (androidManifest != null) {
            int targetSdkVersion = getTargetSdkVersionFromBinaryAndroidManifest(
                    androidManifest.slice());
            int minSchemeVersion = getMinimumSignatureSchemeVersionForTargetSdk(targetSdkVersion);
            // The platform currently only enforces a single minimum signature scheme version, but
            // when later platform versions support another minimum version this will need to be
            // expanded to verify the minimum based on the target and maximum SDK version.
            if (minSchemeVersion > VERSION_JAR_SIGNATURE_SCHEME
                    && maxSdkVersion >= targetSdkVersion) {
                switch (minSchemeVersion) {
                    case VERSION_APK_SIGNATURE_SCHEME_V2:
                        if (result.isVerifiedUsingV2Scheme()) {
                            break;
                        }
                        // Allow this case to fall through to the next as a signature satisfying a
                        // later scheme version will also satisfy this requirement.
                    case VERSION_APK_SIGNATURE_SCHEME_V3:
                        if (result.isVerifiedUsingV3Scheme()
                                || result.isVerifiedUsingV31Scheme()
                                || result.isVerifiedUsingV32Scheme()) {
                            break;
                        }
                        result.addError(Issue.MIN_SIG_SCHEME_FOR_TARGET_SDK_NOT_MET,
                                targetSdkVersion,
                                minSchemeVersion);

                }
            }
        }

        if (result.containsErrors()) {
            return result;
        }

        // Verified
        result.setVerified();
        if (result.isVerifiedUsingV32Scheme()) {
            Result.V32SchemeSignerInfo v32Signer = result.getV32SchemeSigner();
            result.addSignerCertificate(v32Signer.getPqcSignerInfo().getCertificate());
        } else if (result.isVerifiedUsingV31Scheme()) {
            List<Result.V3SchemeSignerInfo> v31Signers = result.getV31SchemeSigners();
            result.addSignerCertificate(v31Signers.get(v31Signers.size() - 1).getCertificate());
        } else if (result.isVerifiedUsingV3Scheme()) {
            List<Result.V3SchemeSignerInfo> v3Signers = result.getV3SchemeSigners();
            result.addSignerCertificate(v3Signers.get(v3Signers.size() - 1).getCertificate());
        } else if (result.isVerifiedUsingV2Scheme()) {
            for (Result.V2SchemeSignerInfo signerInfo : result.getV2SchemeSigners()) {
                result.addSignerCertificate(signerInfo.getCertificate());
            }
        } else if (result.isVerifiedUsingV1Scheme()) {
            for (Result.V1SchemeSignerInfo signerInfo : result.getV1SchemeSigners()) {
                result.addSignerCertificate(signerInfo.getCertificate());
            }
        } else {
            throw new RuntimeException(
                    "APK verified, but has not verified using any of v1, v2 or v3 schemes");
        }

        return result;
    }

    /**
     * Verifies and returns the minimum SDK version, either as provided to the builder or as read
     * from the {@code apk}'s AndroidManifest.xml.
     */
    private int verifyAndGetMinSdkVersion(DataSource apk, ApkUtils.ZipSections zipSections)
            throws ApkFormatException, IOException {
        if (mMinSdkVersion != null) {
            if (mMinSdkVersion < 0) {
                throw new IllegalArgumentException(
                        "minSdkVersion must not be negative: " + mMinSdkVersion);
            }
            if ((mMinSdkVersion != null) && (mMinSdkVersion > mMaxSdkVersion)) {
                throw new IllegalArgumentException(
                        "minSdkVersion (" + mMinSdkVersion + ") > maxSdkVersion (" + mMaxSdkVersion
                                + ")");
            }
            return mMinSdkVersion;
        }

        ByteBuffer androidManifest = null;
        // Need to obtain minSdkVersion from the APK's AndroidManifest.xml
        if (androidManifest == null) {
            androidManifest = getAndroidManifestFromApk(apk, zipSections);
        }
        int minSdkVersion =
                ApkUtils.getMinSdkVersionFromBinaryAndroidManifest(androidManifest.slice());
        if (minSdkVersion > mMaxSdkVersion) {
            throw new IllegalArgumentException(
                    "minSdkVersion from APK (" + minSdkVersion + ") > maxSdkVersion ("
                            + mMaxSdkVersion + ")");
        }
        return minSdkVersion;
    }

    /**
     * Returns the mapping of signature scheme version to signature scheme name for all signature
     * schemes starting from V2 supported by the {@code maxSdkVersion}.
     */
    private static Map<Integer, String> getSupportedSchemeNames(int maxSdkVersion) {
        Map<Integer, String> supportedSchemeNames;
        if (maxSdkVersion >= AndroidSdkVersion.P) {
            supportedSchemeNames = SUPPORTED_APK_SIG_SCHEME_NAMES;
        } else if (maxSdkVersion >= AndroidSdkVersion.N) {
            supportedSchemeNames = new HashMap<>(1);
            supportedSchemeNames.put(ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2,
                    SUPPORTED_APK_SIG_SCHEME_NAMES.get(
                            ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2));
        } else {
            supportedSchemeNames = Collections.emptyMap();
        }
        return supportedSchemeNames;
    }

    /**
     * Verifies the APK's source stamp signature and returns the result of the verification.
     *
     * <p>The APK's source stamp can be considered verified if the result's {@link
     * Result#isVerified} returns {@code true}. The details of the source stamp verification can
     * be obtained from the result's {@link Result#getSourceStampInfo()}} including the success or
     * failure cause from {@link Result.SourceStampInfo#getSourceStampVerificationStatus()}. If the
     * verification fails additional details regarding the failure can be obtained from {@link
     * Result#getAllErrors()}}.
     */
    public Result verifySourceStamp() {
        return verifySourceStamp(null);
    }

    /**
     * Verifies the APK's source stamp signature, including verification that the SHA-256 digest of
     * the stamp signing certificate matches the {@code expectedCertDigest}, and returns the result
     * of the verification.
     *
     * <p>A value of {@code null} for the {@code expectedCertDigest} will verify the source stamp,
     * if present, without verifying the actual source stamp certificate used to sign the source
     * stamp. This can be used to verify an APK contains a properly signed source stamp without
     * verifying a particular signer.
     *
     * @see #verifySourceStamp()
     */
    public Result verifySourceStamp(String expectedCertDigest) {
        Closeable in = null;
        try {
            DataSource apk;
            if (mApkDataSource != null) {
                apk = mApkDataSource;
            } else if (mApkFile != null) {
                RandomAccessFile f = new RandomAccessFile(mApkFile, "r");
                in = f;
                apk = DataSources.asDataSource(f, 0, f.length());
            } else {
                throw new IllegalStateException("APK not provided");
            }
            return verifySourceStamp(apk, expectedCertDigest);
        } catch (IOException e) {
            return createSourceStampResultWithError(
                    Result.SourceStampInfo.SourceStampVerificationStatus.VERIFICATION_ERROR,
                    Issue.UNEXPECTED_EXCEPTION, e);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Compares the digests coming from signature blocks. Returns {@code true} if at least one
     * digest algorithm is present in both digests and actual digests for all common algorithms
     * are the same.
     */
    public static boolean compareDigests(
            Map<ContentDigestAlgorithm, byte[]> firstDigests,
            Map<ContentDigestAlgorithm, byte[]> secondDigests) throws NoSuchAlgorithmException {

        Set<ContentDigestAlgorithm> intersectKeys = new HashSet<>(firstDigests.keySet());
        intersectKeys.retainAll(secondDigests.keySet());
        if (intersectKeys.isEmpty()) {
            return false;
        }

        for (ContentDigestAlgorithm algorithm : intersectKeys) {
            if (!Arrays.equals(firstDigests.get(algorithm),
                    secondDigests.get(algorithm))) {
                return false;
            }
        }
        return true;
    }


    /**
     * Verifies the provided {@code apk}'s source stamp signature, including verification of the
     * SHA-256 digest of the stamp signing certificate matches the {@code expectedCertDigest}, and
     * returns the result of the verification.
     *
     * @see #verifySourceStamp(String)
     */
    private Result verifySourceStamp(DataSource apk, String expectedCertDigest) {
        try {
            ApkUtils.ZipSections zipSections = ApkUtils.findZipSections(apk);
            int minSdkVersion = verifyAndGetMinSdkVersion(apk, zipSections);

            // Attempt to obtain the source stamp's certificate digest from the APK.
            List<CentralDirectoryRecord> cdRecords =
                    V1SchemeVerifier.parseZipCentralDirectory(apk, zipSections);
            CentralDirectoryRecord sourceStampCdRecord = null;
            for (CentralDirectoryRecord cdRecord : cdRecords) {
                if (SOURCE_STAMP_CERTIFICATE_HASH_ZIP_ENTRY_NAME.equals(cdRecord.getName())) {
                    sourceStampCdRecord = cdRecord;
                    break;
                }
            }

            // If the source stamp's certificate digest is not available within the APK then the
            // source stamp cannot be verified; check if a source stamp signing block is in the
            // APK's signature block to determine the appropriate status to return.
            if (sourceStampCdRecord == null) {
                boolean stampSigningBlockFound;
                try {
                    ApkSigningBlockUtils.Result result = new ApkSigningBlockUtils.Result(
                            VERSION_SOURCE_STAMP);
                    ApkSigningBlockUtils.findSignature(apk, zipSections,
                            SourceStampConstants.V2_SOURCE_STAMP_BLOCK_ID, result);
                    stampSigningBlockFound = true;
                } catch (ApkSigningBlockUtils.SignatureNotFoundException e) {
                    stampSigningBlockFound = false;
                }
                if (stampSigningBlockFound) {
                    return createSourceStampResultWithError(
                            Result.SourceStampInfo.SourceStampVerificationStatus.STAMP_NOT_VERIFIED,
                            Issue.SOURCE_STAMP_SIGNATURE_BLOCK_WITHOUT_CERT_DIGEST);
                } else {
                    return createSourceStampResultWithError(
                            Result.SourceStampInfo.SourceStampVerificationStatus.STAMP_MISSING,
                            Issue.SOURCE_STAMP_CERT_DIGEST_AND_SIG_BLOCK_MISSING);
                }
            }

            // Verify that the contents of the source stamp certificate digest match the expected
            // value, if provided.
            byte[] sourceStampCertificateDigest =
                    LocalFileRecord.getUncompressedData(
                            apk,
                            sourceStampCdRecord,
                            zipSections.getZipCentralDirectoryOffset());
            if (expectedCertDigest != null) {
                String actualCertDigest = ApkSigningBlockUtils.toHex(sourceStampCertificateDigest);
                if (!expectedCertDigest.equalsIgnoreCase(actualCertDigest)) {
                    return createSourceStampResultWithError(
                            Result.SourceStampInfo.SourceStampVerificationStatus
                                    .CERT_DIGEST_MISMATCH,
                            Issue.SOURCE_STAMP_EXPECTED_DIGEST_MISMATCH, actualCertDigest,
                            expectedCertDigest);
                }
            }

            Map<Integer, Map<ContentDigestAlgorithm, byte[]>> signatureSchemeApkContentDigests =
                    new HashMap<>();
            Map<Integer, String> supportedSchemeNames = getSupportedSchemeNames(mMaxSdkVersion);
            Set<Integer> foundApkSigSchemeIds = new HashSet<>(2);

            Result result = new Result();
            ApkSigningBlockUtils.Result v3Result = null;
            if (mMaxSdkVersion >= AndroidSdkVersion.P) {
                v3Result = getApkContentDigests(apk, zipSections, foundApkSigSchemeIds,
                        supportedSchemeNames, signatureSchemeApkContentDigests,
                        VERSION_APK_SIGNATURE_SCHEME_V3,
                        Math.max(minSdkVersion, AndroidSdkVersion.P));
                if (v3Result != null && v3Result.containsErrors()) {
                    result.mergeFrom(v3Result);
                    return mergeSourceStampResult(
                            Result.SourceStampInfo.SourceStampVerificationStatus.VERIFICATION_ERROR,
                            result);
                }
            }

            ApkSigningBlockUtils.Result v2Result = null;
            if (mMaxSdkVersion >= AndroidSdkVersion.N && (minSdkVersion < AndroidSdkVersion.P
                    || foundApkSigSchemeIds.isEmpty())) {
                v2Result = getApkContentDigests(apk, zipSections, foundApkSigSchemeIds,
                        supportedSchemeNames, signatureSchemeApkContentDigests,
                        VERSION_APK_SIGNATURE_SCHEME_V2,
                        Math.max(minSdkVersion, AndroidSdkVersion.N));
                if (v2Result != null && v2Result.containsErrors()) {
                    result.mergeFrom(v2Result);
                    return mergeSourceStampResult(
                            Result.SourceStampInfo.SourceStampVerificationStatus.VERIFICATION_ERROR,
                            result);
                }
            }

            if (minSdkVersion < AndroidSdkVersion.N || foundApkSigSchemeIds.isEmpty()) {
                signatureSchemeApkContentDigests.put(VERSION_JAR_SIGNATURE_SCHEME,
                        getApkContentDigestFromV1SigningScheme(cdRecords, apk, zipSections));
            }

            ApkSigResult sourceStampResult =
                    V2SourceStampVerifier.verify(
                            apk,
                            zipSections,
                            sourceStampCertificateDigest,
                            signatureSchemeApkContentDigests,
                            minSdkVersion,
                            mMaxSdkVersion);
            result.mergeFrom(sourceStampResult);
            // Since the caller is only seeking to verify the source stamp the Result can be marked
            // as verified if the source stamp verification was successful.
            if (sourceStampResult.verified) {
                result.setVerified();
            } else {
                // To prevent APK signature verification with a failed / missing source stamp the
                // source stamp verification will only log warnings; to allow the caller to capture
                // the failure reason treat all warnings as errors.
                result.setWarningsAsErrors(true);
            }
            return result;
        } catch (ApkFormatException | IOException | ZipFormatException e) {
            return createSourceStampResultWithError(
                    Result.SourceStampInfo.SourceStampVerificationStatus.VERIFICATION_ERROR,
                    Issue.MALFORMED_APK, e);
        } catch (NoSuchAlgorithmException e) {
            return createSourceStampResultWithError(
                    Result.SourceStampInfo.SourceStampVerificationStatus.VERIFICATION_ERROR,
                    Issue.UNEXPECTED_EXCEPTION, e);
        } catch (SignatureNotFoundException e) {
            return createSourceStampResultWithError(
                    Result.SourceStampInfo.SourceStampVerificationStatus.STAMP_NOT_VERIFIED,
                    Issue.SOURCE_STAMP_SIG_MISSING);
        }
    }

    /**
     * Creates and returns a {@code Result} that can be returned for source stamp verification
     * with the provided source stamp {@code verificationStatus}, and logs an error for the
     * specified {@code issue} and {@code params}.
     */
    private static Result createSourceStampResultWithError(
            Result.SourceStampInfo.SourceStampVerificationStatus verificationStatus, Issue issue,
            Object... params) {
        Result result = new Result();
        result.addError(issue, params);
        return mergeSourceStampResult(verificationStatus, result);
    }

    /**
     * Creates a new {@link Result.SourceStampInfo} under the provided {@code result} and sets the
     * source stamp status to the provided {@code verificationStatus}.
     */
    private static Result mergeSourceStampResult(
            Result.SourceStampInfo.SourceStampVerificationStatus verificationStatus,
            Result result) {
        result.mSourceStampInfo = new Result.SourceStampInfo(verificationStatus);
        return result;
    }

    /**
     * Gets content digests, signing lineage and certificates from the given {@code schemeId} block
     * alongside encountered errors info and creates a new {@code Result} containing all this
     * information.
     */
    public static Result getSigningBlockResult(
        DataSource apk, ApkUtils.ZipSections zipSections, int sdkVersion, int schemeId)
        throws IOException, NoSuchAlgorithmException{
        Map<Integer, Map<ContentDigestAlgorithm, byte[]>> sigSchemeApkContentDigests =
                new HashMap<>();
        Map<Integer, String> supportedSchemeNames = getSupportedSchemeNames(sdkVersion);
        Set<Integer> foundApkSigSchemeIds = new HashSet<>(2);

        Result result = new Result();
        result.mergeFrom(getApkContentDigests(apk, zipSections,
                foundApkSigSchemeIds, supportedSchemeNames, sigSchemeApkContentDigests,
                schemeId, sdkVersion, sdkVersion));
        return result;
    }

    /**
     * Gets the content digest from the {@code result}'s signers. Ignores {@code ContentDigest}s
     * for which {@code SignatureAlgorithm} is {@code null}.
     */
    public static Map<ContentDigestAlgorithm, byte[]> getContentDigestsFromResult(
        Result result, int schemeId) {
        Map<ContentDigestAlgorithm, byte[]>  apkContentDigests = new HashMap<>();
        if (!(schemeId == VERSION_APK_SIGNATURE_SCHEME_V2
                || schemeId == VERSION_APK_SIGNATURE_SCHEME_V3
                || schemeId == VERSION_APK_SIGNATURE_SCHEME_V31)) {
            return apkContentDigests;
        }
        switch (schemeId) {
            case VERSION_APK_SIGNATURE_SCHEME_V2:
                for (V2SchemeSignerInfo signerInfo : result.getV2SchemeSigners()) {
                    getContentDigests(signerInfo.getContentDigests(), apkContentDigests);
                }
                break;
            case VERSION_APK_SIGNATURE_SCHEME_V3:
                for (Result.V3SchemeSignerInfo signerInfo : result.getV3SchemeSigners()) {
                    getContentDigests(signerInfo.getContentDigests(), apkContentDigests);
                }
                break;
            case  VERSION_APK_SIGNATURE_SCHEME_V31:
                for (Result.V3SchemeSignerInfo signerInfo : result.getV31SchemeSigners()) {
                    getContentDigests(signerInfo.getContentDigests(), apkContentDigests);
                }
                break;
        }
        return apkContentDigests;
    }

    private static void getContentDigests(
            List<ContentDigest> digests, Map<ContentDigestAlgorithm, byte[]> contentDigestsMap) {
        for (ApkSigningBlockUtils.Result.SignerInfo.ContentDigest contentDigest :
            digests) {
            SignatureAlgorithm signatureAlgorithm = SignatureAlgorithm.findById(
                    contentDigest.getSignatureAlgorithmId());
            if (signatureAlgorithm == null) {
                continue;
            }
            contentDigestsMap.put(signatureAlgorithm.getContentDigestAlgorithm(),
                    contentDigest.getValue());
        }
    }

    /**
     * Checks whether a given {@code result} contains errors indicating that a signing certificate
     * lineage is incorrect.
     */
    public static boolean containsLineageErrors(
        Result result) {
        if (!result.containsErrors()) {
            return false;
        }

        return (result.getAllErrors().stream().map(i -> i.getIssue())
                .anyMatch(error -> LINEAGE_RELATED_ISSUES.contains(error)));
    }


    /**
     * Gets a lineage from the first signer from a given {@code result}.
     * If the {@code result} contains errors related to the lineage incorrectness or there are no
     * signers or certificates, it returns {@code null}.
     * If the lineage is empty but there is a signer, it returns a 1-element lineage containing
     * the signing key.
     */
    public static SigningCertificateLineage getLineageFromResult(
        Result result, int sdkVersion, int schemeId)
        throws CertificateEncodingException, InvalidKeyException, NoSuchAlgorithmException,
        SignatureException {
        if (!(schemeId == VERSION_APK_SIGNATURE_SCHEME_V3
                        || schemeId == VERSION_APK_SIGNATURE_SCHEME_V31)
                || containsLineageErrors(result)) {
            return null;
        }
        List<V3SchemeSignerInfo> signersInfo =
                schemeId == VERSION_APK_SIGNATURE_SCHEME_V3 ?
                        result.getV3SchemeSigners() : result.getV31SchemeSigners();
        if (signersInfo.isEmpty()) {
            return null;
        }
        V3SchemeSignerInfo firstSignerInfo = signersInfo.get(0);
        SigningCertificateLineage lineage = firstSignerInfo.mSigningCertificateLineage;
        if (lineage == null && firstSignerInfo.getCertificate() != null) {
            try {
                lineage =
                        new SigningCertificateLineage.Builder(
                                        new SignerConfig.Builder(
                                                        /* keyConfig= */ (KeyConfig) null,
                                                        firstSignerInfo.getCertificate())
                                                .build())
                                .build();
            } catch (Exception e) {
                return null;
            }
        }
        return lineage;
    }

    /**
     * Obtains the APK content digest(s) and adds them to the provided {@code
     * sigSchemeApkContentDigests}, returning an {@code ApkSigningBlockUtils.Result} that can be
     * merged with a {@code Result} to notify the client of any errors.
     *
     * <p>Note, this method currently only supports signature scheme V2 and V3; to obtain the
     * content digests for V1 signatures use {@link
     * #getApkContentDigestFromV1SigningScheme(List, DataSource, ApkUtils.ZipSections)}. If a
     * signature scheme version other than V2 or V3 is provided a {@code null} value will be
     * returned.
     */
    private ApkSigningBlockUtils.Result getApkContentDigests(DataSource apk,
            ApkUtils.ZipSections zipSections, Set<Integer> foundApkSigSchemeIds,
            Map<Integer, String> supportedSchemeNames,
            Map<Integer, Map<ContentDigestAlgorithm, byte[]>> sigSchemeApkContentDigests,
            int apkSigSchemeVersion, int minSdkVersion)
            throws IOException, NoSuchAlgorithmException {
        return getApkContentDigests(apk, zipSections, foundApkSigSchemeIds, supportedSchemeNames,
                sigSchemeApkContentDigests, apkSigSchemeVersion, minSdkVersion, mMaxSdkVersion);
    }


    /**
     * Obtains the APK content digest(s) and adds them to the provided {@code
     * sigSchemeApkContentDigests}, returning an {@code ApkSigningBlockUtils.Result} that can be
     * merged with a {@code Result} to notify the client of any errors.
     *
     * <p>Note, this method currently only supports signature scheme V2 and V3; to obtain the
     * content digests for V1 signatures use {@link
     * #getApkContentDigestFromV1SigningScheme(List, DataSource, ApkUtils.ZipSections)}. If a
     * signature scheme version other than V2 or V3 is provided a {@code null} value will be
     * returned.
     */
    private static ApkSigningBlockUtils.Result getApkContentDigests(DataSource apk,
            ApkUtils.ZipSections zipSections, Set<Integer> foundApkSigSchemeIds,
            Map<Integer, String> supportedSchemeNames,
            Map<Integer, Map<ContentDigestAlgorithm, byte[]>> sigSchemeApkContentDigests,
            int apkSigSchemeVersion, int minSdkVersion, int maxSdkVersion)
            throws IOException, NoSuchAlgorithmException {
        if (!(apkSigSchemeVersion == VERSION_APK_SIGNATURE_SCHEME_V2
                || apkSigSchemeVersion == VERSION_APK_SIGNATURE_SCHEME_V3
                || apkSigSchemeVersion == VERSION_APK_SIGNATURE_SCHEME_V31)) {
            return null;
        }
        ApkSigningBlockUtils.Result result = new ApkSigningBlockUtils.Result(apkSigSchemeVersion);
        SignatureInfo signatureInfo;
        try {
            int sigSchemeBlockId;
            switch (apkSigSchemeVersion) {
                case VERSION_APK_SIGNATURE_SCHEME_V31:
                    sigSchemeBlockId = V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID;
                    break;
                case VERSION_APK_SIGNATURE_SCHEME_V3:
                    sigSchemeBlockId = V3SchemeConstants.APK_SIGNATURE_SCHEME_V3_BLOCK_ID;
                    break;
                default:
                    sigSchemeBlockId =
                        V2SchemeConstants.APK_SIGNATURE_SCHEME_V2_BLOCK_ID;
            }
            signatureInfo = ApkSigningBlockUtils.findSignature(apk, zipSections,
                    sigSchemeBlockId, result);
        } catch (ApkSigningBlockUtils.SignatureNotFoundException e) {
            return null;
        }
        foundApkSigSchemeIds.add(apkSigSchemeVersion);

        Set<ContentDigestAlgorithm> contentDigestsToVerify = new HashSet<>(1);
        if (apkSigSchemeVersion == VERSION_APK_SIGNATURE_SCHEME_V2) {
            V2SchemeVerifier.parseSigners(signatureInfo.signatureBlock,
                    contentDigestsToVerify, supportedSchemeNames,
                    foundApkSigSchemeIds, minSdkVersion, maxSdkVersion, result);
        } else {
            V3SchemeVerifier.parseSigners(signatureInfo.signatureBlock,
                    contentDigestsToVerify, result);
        }
        Map<ContentDigestAlgorithm, byte[]> apkContentDigests = new EnumMap<>(
                ContentDigestAlgorithm.class);
        for (ApkSigningBlockUtils.Result.SignerInfo signerInfo : result.signers) {
            for (ApkSigningBlockUtils.Result.SignerInfo.ContentDigest contentDigest :
                    signerInfo.contentDigests) {
                SignatureAlgorithm signatureAlgorithm = SignatureAlgorithm.findById(
                        contentDigest.getSignatureAlgorithmId());
                if (signatureAlgorithm == null) {
                    continue;
                }
                apkContentDigests.put(signatureAlgorithm.getContentDigestAlgorithm(),
                        contentDigest.getValue());
            }
        }
        sigSchemeApkContentDigests.put(apkSigSchemeVersion, apkContentDigests);
        return result;
    }

    private static void checkV4AndV42Signers(
            int minSdkVersion, int maxSdkVersion, Result result) {
        if (!result.isVerifiedUsingV32Scheme()
                && !result.isVerifiedUsingV31Scheme()
                && !result.isVerifiedUsingV3Scheme()
                && !result.isVerifiedUsingV2Scheme()) {
            throw new RuntimeException("V4 signature must be also verified with V2/V3");
        }

        List<Result.V4SchemeSignerInfo> v4Signers = result.getV4SchemeSigners();
        Result.V4SchemeSignerInfo defaultV4Signer = null;
        List<Result.V4SchemeSignerInfo> v41Signers = new ArrayList<>();
        for (Result.V4SchemeSignerInfo v4Signer : v4Signers) {
            if (v4Signer.getBlockId() == 0) {
                if (defaultV4Signer == null && !result.isV4DefaultSignerPlaceholder()) {
                    defaultV4Signer = v4Signer;
                } else {
                    result.addError(Issue.V4_SIG_MULTIPLE_SIGNERS);
                }
            } else if (v4Signer.getBlockId()
                    == V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID) {
                v41Signers.add(v4Signer);
            } else {
                result.addError(Issue.V41_SIG_UNKNOWN_BLOCK_ID, v4Signer.getBlockId());
            }
        }
        if (v41Signers.size() > 1) {
            result.addError(Issue.V4_SIG_MULTIPLE_SIGNERS);
            return;
        }

        checkV42Entries(minSdkVersion, maxSdkVersion, v41Signers, result);
        if (result.containsErrors()) {
            return;
        }

        int firstClassicalDefaultSdk =
                findFirstSdkUsingClassicalDefaultSlot(result, minSdkVersion, maxSdkVersion);
        boolean isDefaultSlotActive = (firstClassicalDefaultSdk != -1);

        if (result.isV4DefaultSignerPlaceholder() || defaultV4Signer == null) {
            if (isDefaultSlotActive) {
                result.addError(
                        Issue.V42_SIG_PLACEHOLDER_DEFAULT_SIGNER_USED, firstClassicalDefaultSdk);
            }
            return;
        }

        if (!result.isVerifiedUsingV3Scheme() && !result.isVerifiedUsingV2Scheme()) {
            result.addError(Issue.V4_SIG_V2_V3_SIGNERS_MISMATCH);
            return;
        }

        List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> digestsFromV4 =
                defaultV4Signer.getContentDigests();
        if (digestsFromV4.size() != 1) {
            result.addError(Issue.V4_SIG_UNEXPECTED_DIGESTS, digestsFromV4.size());
            if (digestsFromV4.isEmpty()) {
                return;
            }
        }
        final byte[] digestFromV4 = digestsFromV4.get(0).getValue();

        if (result.isVerifiedUsingV3Scheme()) {
            checkV4Signer(
                    result.getV3SchemeSigners(), defaultV4Signer.mCerts, digestFromV4, result);
        } else {
            List<Result.V2SchemeSignerInfo> v2Signers = result.getV2SchemeSigners();
            if (v2Signers.size() != 1) {
                result.addError(Issue.V4_SIG_MULTIPLE_SIGNERS);
            }
            checkV4Certificate(defaultV4Signer.mCerts, v2Signers.get(0).mCerts, result);
            final byte[] digestFromV2 = pickBestDigestForV4(v2Signers.get(0).getContentDigests());
            if (!Arrays.equals(digestFromV4, digestFromV2)) {
                result.addError(
                        Issue.V4_SIG_V2_V3_DIGESTS_MISMATCH,
                        2,
                        toHex(digestFromV2),
                        toHex(digestFromV4));
            }
        }
    }

    private static void checkV42Entries(
            int minSdkVersion,
            int maxSdkVersion,
            List<Result.V4SchemeSignerInfo> v41Signers,
            Result result) {
        List<Result.V42EntryInfo> v42Entries = result.getV42Entries();
        boolean hasMatchedV42Entry = false;

        // 1. Check for overlapping SDK ranges among supported v1 entries for the same block ID.
        // Unsupported entry versions are skipped and excluded from overlap checks.
        for (int i = 0; i < v42Entries.size(); i++) {
            Result.V42EntryInfo a = v42Entries.get(i);
            if (a.getEntryVersion() != V4ExtensionRegion.ENTRY_VERSION_1) {
                continue;
            }
            for (int j = i + 1; j < v42Entries.size(); j++) {
                Result.V42EntryInfo b = v42Entries.get(j);
                if (b.getEntryVersion() != V4ExtensionRegion.ENTRY_VERSION_1) {
                    continue;
                }
                if (a.getBlockId() == b.getBlockId()) {
                    int overlapMin = Math.max(a.getMinSdkVersion(), b.getMinSdkVersion());
                    int overlapMax = Math.min(a.getMaxSdkVersion(), b.getMaxSdkVersion());
                    if (overlapMin <= overlapMax) {
                        result.addError(
                                Issue.V42_SIG_OVERLAPPING_ENTRIES,
                                a.getBlockId(),
                                a.getEntryVersion(),
                                a.getMinSdkVersion(),
                                a.getMaxSdkVersion(),
                                b.getMinSdkVersion(),
                                b.getMaxSdkVersion());
                    }
                }
            }
        }
        if (result.containsErrors()) {
            return;
        }

        // Warn on any v1 extension entry with an unrecognized block ID.
        for (Result.V42EntryInfo entry : v42Entries) {
            if (entry.getEntryVersion() != V4ExtensionRegion.ENTRY_VERSION_1) {
                continue;
            }
            if (entry.getBlockId() != V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID
                    && entry.getBlockId() != V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID
                    && entry.getBlockId() != V3SchemeConstants.APK_SIGNATURE_SCHEME_V3_BLOCK_ID
                    && entry.getBlockId() != V2SchemeConstants.APK_SIGNATURE_SCHEME_V2_BLOCK_ID) {
                result.addWarning(
                        Issue.V42_SIG_UNMATCHED_ENTRY,
                        entry.getBlockId(),
                        entry.getMinSdkVersion(),
                        entry.getMaxSdkVersion());
            }
        }

        // 2. If V3.2 verified, cross-check 0x70e1c89f entries and verify SDK coverage on both
        // released (REL) and development builds.
        List<int[]> v32CoveredRel = new ArrayList<>();
        List<int[]> v32CoveredDev = new ArrayList<>();
        if (result.isVerifiedUsingV32Scheme() && result.getV32SchemeSigner() != null) {
            Result.V32SchemeSignerInfo v32Signer = result.getV32SchemeSigner();
            Result.V3SchemeSignerInfo classicalV32 = v32Signer.getClassicalSignerInfo();
            Result.V3SchemeSignerInfo pqcV32 = v32Signer.getPqcSignerInfo();

            if (minSdkVersion <= MIN_SDK_WITH_V32_SUPPORT
                    && maxSdkVersion >= MIN_SDK_WITH_V32_SUPPORT
                    && pqcV32.getMinSdkVersion() <= MIN_SDK_WITH_V32_SUPPORT
                    && pqcV32.getMaxSdkVersion() >= MIN_SDK_WITH_V32_SUPPORT
                    && !(pqcV32.getMinSdkVersion() == MIN_SDK_WITH_V32_SUPPORT
                            && pqcV32.getSignerTargetsDevRelease())) {
                result.addWarning(Issue.V42_SIG_HYBRID_TARGETS_SDK_37, pqcV32.getMinSdkVersion());
            }

            int[] v32SignerRel =
                    effectiveSignerRange(pqcV32, MIN_SDK_WITH_V32_SUPPORT, /* isRelease= */ true);
            int[] v32SignerDev =
                    effectiveSignerRange(pqcV32, MIN_SDK_WITH_V32_SUPPORT, /* isRelease= */ false);
            List<int[]> v32EntryRelIntervals = new ArrayList<>();
            List<int[]> v32EntryDevIntervals = new ArrayList<>();
            for (Result.V42EntryInfo entry : v42Entries) {
                if (entry.getEntryVersion() != V4ExtensionRegion.ENTRY_VERSION_1
                        || entry.getBlockId()
                                != V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID) {
                    continue;
                }
                List<Result.V4SchemeSignerInfo> entrySigners = entry.getSigners();
                if (entrySigners.size() != 2) {
                    result.addError(
                            Issue.V42_SIG_WRONG_SIGNER_COUNT,
                            entry.getBlockId(),
                            entrySigners.size(),
                            2);
                    return;
                }
                Result.V4SchemeSignerInfo s1 = entrySigners.get(0);
                Result.V4SchemeSignerInfo s2 = entrySigners.get(1);
                boolean isS1Pqc = ApkSigningBlockUtils.isPqcSigner(s1.mCerts);
                boolean isS2Pqc = ApkSigningBlockUtils.isPqcSigner(s2.mCerts);
                if (isS1Pqc == isS2Pqc) {
                    result.addError(
                            Issue.V42_SIG_HYBRID_SIGNER_ROLES_MISMATCH,
                            isS1Pqc ? "PQC" : "classical");
                    return;
                }
                int[] entryRel = effectiveEntryRange(entry, /* isRelease= */ true);
                int[] entryDev = effectiveEntryRange(entry, /* isRelease= */ false);
                int[] relOverlap = intersectRanges(entryRel, v32SignerRel);
                int[] devOverlap = intersectRanges(entryDev, v32SignerDev);
                if (relOverlap != null || devOverlap != null) {
                    Result.V4SchemeSignerInfo v4Classical = isS1Pqc ? s2 : s1;
                    Result.V4SchemeSignerInfo v4Pqc = isS1Pqc ? s1 : s2;
                    checkV4SingleSignerInfo(classicalV32, v4Classical, result);
                    checkV4SingleSignerInfo(pqcV32, v4Pqc, result);
                    if (result.containsErrors()) {
                        return;
                    }
                    if (entryRel != null) {
                        v32EntryRelIntervals.add(entryRel);
                    }
                    if (entryDev != null) {
                        v32EntryDevIntervals.add(entryDev);
                    }
                    if (overlapsV42CheckedWindow(
                            relOverlap, devOverlap, minSdkVersion, maxSdkVersion)) {
                        hasMatchedV42Entry = true;
                    }
                } else {
                    result.addWarning(
                            Issue.V42_SIG_UNMATCHED_ENTRY,
                            entry.getBlockId(),
                            entry.getMinSdkVersion(),
                            entry.getMaxSdkVersion());
                }
            }

            // On released builds, V4.2 extension entries are parsed on SDK >= 38; on development
            // builds, Android D dev builds report SDK_INT == 37 with a non-REL codename.
            if (v32SignerRel != null) {
                int relMin =
                        Math.max(minSdkVersion, Math.max(AndroidSdkVersion.C + 1, v32SignerRel[0]));
                int relMax = Math.min(maxSdkVersion, v32SignerRel[1]);
                int[] relGap = findFirstUncoveredRange(relMin, relMax, v32EntryRelIntervals);
                if (relGap != null) {
                    result.addError(
                            Issue.V42_SIG_MISSING_ENTRY_FOR_SIGNER,
                            V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID,
                            relGap[0],
                            relGap[1]);
                    return;
                }
                int supRelMin = Math.max(minSdkVersion, v32SignerRel[0]);
                if (supRelMin <= relMax) {
                    v32CoveredRel.add(new int[] {supRelMin, relMax});
                }
            }
            if (v32SignerDev != null) {
                int devMin =
                        Math.max(minSdkVersion, Math.max(AndroidSdkVersion.C, v32SignerDev[0]));
                int devMax = Math.min(maxSdkVersion, v32SignerDev[1]);
                int[] devGap = findFirstUncoveredRange(devMin, devMax, v32EntryDevIntervals);
                if (devGap != null) {
                    result.addError(
                            Issue.V42_SIG_MISSING_ENTRY_FOR_SIGNER,
                            V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID,
                            devGap[0],
                            devGap[1]);
                    return;
                }
                int supDevMin = Math.max(minSdkVersion, v32SignerDev[0]);
                if (supDevMin <= devMax) {
                    v32CoveredDev.add(new int[] {supDevMin, devMax});
                }
            }
        } else {
            for (Result.V42EntryInfo entry : v42Entries) {
                if (entry.getEntryVersion() == V4ExtensionRegion.ENTRY_VERSION_1
                        && entry.getBlockId()
                                == V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID) {
                    result.addWarning(
                            Issue.V42_SIG_UNMATCHED_ENTRY,
                            entry.getBlockId(),
                            entry.getMinSdkVersion(),
                            entry.getMaxSdkVersion());
                }
            }
        }

        // 3. Cross-check V3.1 signers against V4.1 SigningInfoBlock and/or 0x1b93ad61 V4.2 entries.
        List<Result.V42EntryInfo> v31V42Entries = new ArrayList<>();
        for (Result.V42EntryInfo entry : v42Entries) {
            if (entry.getEntryVersion() == V4ExtensionRegion.ENTRY_VERSION_1
                    && entry.getBlockId() == V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID) {
                v31V42Entries.add(entry);
            }
        }

        if (result.isVerifiedUsingV31Scheme()) {
            List<Result.V3SchemeSignerInfo> v31Signers = result.getV31SchemeSigners();

            Set<Result.V3SchemeSignerInfo> entryMatchedV31Signers = new HashSet<>();
            Map<Result.V3SchemeSignerInfo, List<Result.V42EntryInfo>> entriesByV31Signer =
                    new HashMap<>();
            for (Result.V42EntryInfo entry : v31V42Entries) {
                if (entry.getSigners().size() != 1) {
                    result.addError(
                            Issue.V42_SIG_WRONG_SIGNER_COUNT,
                            entry.getBlockId(),
                            entry.getSigners().size(),
                            1);
                    return;
                }
                Result.V4SchemeSignerInfo v4EntrySigner = entry.getSigners().get(0);
                int[] entryRel = effectiveEntryRange(entry, /* isRelease= */ true);
                int[] entryDev = effectiveEntryRange(entry, /* isRelease= */ false);
                List<Result.V3SchemeSignerInfo> matchedV31List = new ArrayList<>();
                for (Result.V3SchemeSignerInfo v31Signer : v31Signers) {
                    int[] signerRel =
                            effectiveSignerRange(
                                    v31Signer, MIN_SDK_WITH_V31_SUPPORT, /* isRelease= */ true);
                    int[] signerDev = effectiveV31SignerRangeOnDev(v31Signer, v31Signers);
                    if (intersectRanges(entryRel, signerRel) != null
                            || intersectRanges(entryDev, signerDev) != null) {
                        matchedV31List.add(v31Signer);
                    }
                }
                if (matchedV31List.isEmpty()) {
                    result.addWarning(
                            Issue.V42_SIG_UNMATCHED_ENTRY,
                            entry.getBlockId(),
                            entry.getMinSdkVersion(),
                            entry.getMaxSdkVersion());
                } else {
                    for (Result.V3SchemeSignerInfo matchedV31 : matchedV31List) {
                        entryMatchedV31Signers.add(matchedV31);
                        checkV4SingleSignerInfo(matchedV31, v4EntrySigner, result);
                        if (result.containsErrors()) {
                            return;
                        }
                        entriesByV31Signer
                                .computeIfAbsent(matchedV31, k -> new ArrayList<>())
                                .add(entry);
                        int[] signerRel =
                                effectiveSignerRange(
                                        matchedV31,
                                        MIN_SDK_WITH_V31_SUPPORT,
                                        /* isRelease= */ true);
                        int[] signerDev = effectiveV31SignerRangeOnDev(matchedV31, v31Signers);
                        int[] relOverlap = intersectRanges(entryRel, signerRel);
                        int[] devOverlap = intersectRanges(entryDev, signerDev);
                        if (overlapsV42CheckedWindow(
                                relOverlap, devOverlap, minSdkVersion, maxSdkVersion)) {
                            hasMatchedV42Entry = true;
                        }
                    }
                }
            }

            Result.V3SchemeSignerInfo v41CoveredSigner = null;
            if (!v41Signers.isEmpty()) {
                Result.V4SchemeSignerInfo v41Signer = v41Signers.get(0);
                if (v31Signers.size() == 1 && v31V42Entries.isEmpty()) {
                    v41CoveredSigner = v31Signers.get(0);
                } else {
                    for (Result.V3SchemeSignerInfo candidate : v31Signers) {
                        if (entryMatchedV31Signers.contains(candidate)) {
                            continue;
                        }
                        try {
                            if (candidate.getCertificate() != null
                                    && v41Signer.getCertificate() != null
                                    && Arrays.equals(
                                            candidate.getCertificate().getEncoded(),
                                            v41Signer.getCertificate().getEncoded())) {
                                v41CoveredSigner = candidate;
                                break;
                            }
                        } catch (CertificateEncodingException e) {
                            throw new RuntimeException("Failed to encode APK signer cert", e);
                        }
                    }
                    if (v41CoveredSigner == null) {
                        for (Result.V3SchemeSignerInfo candidate : v31Signers) {
                            try {
                                if (candidate.getCertificate() != null
                                        && v41Signer.getCertificate() != null
                                        && Arrays.equals(
                                                candidate.getCertificate().getEncoded(),
                                                v41Signer.getCertificate().getEncoded())) {
                                    v41CoveredSigner = candidate;
                                    break;
                                }
                            } catch (CertificateEncodingException e) {
                                throw new RuntimeException("Failed to encode APK signer cert", e);
                            }
                        }
                    }
                    if (v41CoveredSigner == null) {
                        v41CoveredSigner = v31Signers.get(0);
                    }
                }
                checkV4SingleSignerInfo(v41CoveredSigner, v41Signer, result);
                if (result.containsErrors()) {
                    return;
                }
            }

            for (Result.V3SchemeSignerInfo v31Signer : v31Signers) {
                if (v31Signer == v41CoveredSigner) {
                    continue;
                }
                List<int[]> coveredRel = new ArrayList<>(v32CoveredRel);
                List<int[]> coveredDev = new ArrayList<>(v32CoveredDev);
                List<Result.V42EntryInfo> signerEntries = entriesByV31Signer.get(v31Signer);
                if (signerEntries != null) {
                    for (Result.V42EntryInfo entry : signerEntries) {
                        int[] entryRel = effectiveEntryRange(entry, /* isRelease= */ true);
                        if (entryRel != null) {
                            coveredRel.add(entryRel);
                        }
                        int[] entryDev = effectiveEntryRange(entry, /* isRelease= */ false);
                        if (entryDev != null) {
                            coveredDev.add(entryDev);
                        }
                    }
                }
                int[] signerRel =
                        effectiveSignerRange(
                                v31Signer, MIN_SDK_WITH_V31_SUPPORT, /* isRelease= */ true);
                if (signerRel != null) {
                    int relMin = Math.max(minSdkVersion, signerRel[0]);
                    int relMax = Math.min(maxSdkVersion, signerRel[1]);
                    int[] relGap = findFirstUncoveredRange(relMin, relMax, coveredRel);
                    if (relGap != null) {
                        if (relGap[0] <= AndroidSdkVersion.C && v41Signers.isEmpty()) {
                            result.addError(Issue.V41_SIG_NEEDS_TWO_SIGNERS);
                        } else {
                            result.addError(
                                    Issue.V42_SIG_MISSING_ENTRY_FOR_SIGNER,
                                    V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID,
                                    relGap[0],
                                    relGap[1]);
                        }
                        return;
                    }
                }
                int[] signerDev = effectiveV31SignerRangeOnDev(v31Signer, v31Signers);
                if (signerDev != null) {
                    int devMin = Math.max(minSdkVersion, signerDev[0]);
                    int devMax = Math.min(maxSdkVersion, signerDev[1]);
                    int[] devGap = findFirstUncoveredRange(devMin, devMax, coveredDev);
                    if (devGap != null) {
                        if (devGap[0] < AndroidSdkVersion.C && v41Signers.isEmpty()) {
                            result.addError(Issue.V41_SIG_NEEDS_TWO_SIGNERS);
                        } else {
                            result.addError(
                                    Issue.V42_SIG_MISSING_ENTRY_FOR_SIGNER,
                                    V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID,
                                    devGap[0],
                                    devGap[1]);
                        }
                        return;
                    }
                }
            }
        } else {
            if (!v41Signers.isEmpty()) {
                result.addError(Issue.V4_SIG_MULTIPLE_SIGNERS);
                return;
            }
            for (Result.V42EntryInfo entry : v31V42Entries) {
                result.addWarning(
                        Issue.V42_SIG_UNMATCHED_ENTRY,
                        entry.getBlockId(),
                        entry.getMinSdkVersion(),
                        entry.getMaxSdkVersion());
            }
        }

        // 4. Cross-check 0xf05368c0 (V3.0) V4.2 entries against V3.0 signers.
        for (Result.V42EntryInfo entry : v42Entries) {
            if (entry.getEntryVersion() != V4ExtensionRegion.ENTRY_VERSION_1
                    || entry.getBlockId() != V3SchemeConstants.APK_SIGNATURE_SCHEME_V3_BLOCK_ID) {
                continue;
            }
            if (!result.isVerifiedUsingV3Scheme()) {
                result.addWarning(
                        Issue.V42_SIG_UNMATCHED_ENTRY,
                        entry.getBlockId(),
                        entry.getMinSdkVersion(),
                        entry.getMaxSdkVersion());
                continue;
            }
            if (entry.getSigners().size() != 1) {
                result.addError(
                        Issue.V42_SIG_WRONG_SIGNER_COUNT,
                        entry.getBlockId(),
                        entry.getSigners().size(),
                        1);
                return;
            }
            Result.V4SchemeSignerInfo v4EntrySigner = entry.getSigners().get(0);
            int[] entryRel = effectiveEntryRange(entry, /* isRelease= */ true);
            int[] entryDev = effectiveEntryRange(entry, /* isRelease= */ false);
            boolean matchedAny = false;
            for (Result.V3SchemeSignerInfo v3Signer : result.getV3SchemeSigners()) {
                int[] v3Range =
                        new int[] {v3Signer.getMinSdkVersion(), v3Signer.getMaxSdkVersion()};
                int[] relOverlap = intersectRanges(entryRel, v3Range);
                int[] devOverlap = intersectRanges(entryDev, v3Range);
                if (relOverlap != null || devOverlap != null) {
                    matchedAny = true;
                    checkV4SingleSignerInfo(v3Signer, v4EntrySigner, result);
                    if (result.containsErrors()) {
                        return;
                    }
                    if (overlapsV42CheckedWindow(
                            relOverlap, devOverlap, minSdkVersion, maxSdkVersion)) {
                        hasMatchedV42Entry = true;
                    }
                }
            }
            if (!matchedAny) {
                result.addWarning(
                        Issue.V42_SIG_UNMATCHED_ENTRY,
                        entry.getBlockId(),
                        entry.getMinSdkVersion(),
                        entry.getMaxSdkVersion());
            }
        }

        // 5. Cross-check 0x7109871a (V2) V4.2 entries against the V2 signer.
        for (Result.V42EntryInfo entry : v42Entries) {
            if (entry.getEntryVersion() != V4ExtensionRegion.ENTRY_VERSION_1
                    || entry.getBlockId() != V2SchemeConstants.APK_SIGNATURE_SCHEME_V2_BLOCK_ID) {
                continue;
            }
            if (!result.isVerifiedUsingV2Scheme()) {
                result.addWarning(
                        Issue.V42_SIG_UNMATCHED_ENTRY,
                        entry.getBlockId(),
                        entry.getMinSdkVersion(),
                        entry.getMaxSdkVersion());
                continue;
            }
            if (entry.getSigners().size() != 1) {
                result.addError(
                        Issue.V42_SIG_WRONG_SIGNER_COUNT,
                        entry.getBlockId(),
                        entry.getSigners().size(),
                        1);
                return;
            }
            int[] v2Range = new int[] {AndroidSdkVersion.N, Integer.MAX_VALUE};
            int[] relOverlap =
                    intersectRanges(effectiveEntryRange(entry, /* isRelease= */ true), v2Range);
            int[] devOverlap =
                    intersectRanges(effectiveEntryRange(entry, /* isRelease= */ false), v2Range);
            if (relOverlap == null && devOverlap == null) {
                result.addWarning(
                        Issue.V42_SIG_UNMATCHED_ENTRY,
                        entry.getBlockId(),
                        entry.getMinSdkVersion(),
                        entry.getMaxSdkVersion());
                continue;
            }
            List<Result.V2SchemeSignerInfo> v2Signers = result.getV2SchemeSigners();
            if (v2Signers.size() != 1) {
                result.addError(Issue.V4_SIG_MULTIPLE_SIGNERS);
                return;
            }
            checkV4SingleSignerInfo(v2Signers.get(0), entry.getSigners().get(0), result);
            if (result.containsErrors()) {
                return;
            }
            if (overlapsV42CheckedWindow(relOverlap, devOverlap, minSdkVersion, maxSdkVersion)) {
                hasMatchedV42Entry = true;
            }
        }

        if (!result.containsErrors()) {
            result.mVerifiedUsingV42ExtensionRegion = hasMatchedV42Entry;
        }
    }

    /**
     * Returns the inclusive SDK range {@code [min, max]} on which {@code entry} is selectable by
     * the platform on released or development builds, or {@code null} if it is never selectable.
     *
     * <p>V4.2 extension entries are parsed on released builds starting at SDK 38 and on pre-release
     * development builds starting at encoded SDK 37; dev-flagged entries are skipped on released
     * builds whose SDK equals {@code entry.getMinSdkVersion()}.
     *
     * @param isRelease whether to evaluate selection on released ({@code "REL"}) builds rather than
     *     development builds
     * @return the inclusive {@code [min, max]} SDK range, or {@code null} if empty
     */
    private static int[] effectiveEntryRange(Result.V42EntryInfo entry, boolean isRelease) {
        if (entry.getEntryVersion() != V4ExtensionRegion.ENTRY_VERSION_1) {
            return null;
        }
        int minSupportedSdk = isRelease ? AndroidSdkVersion.C + 1 : AndroidSdkVersion.C;
        long entryMin = entry.getMinSdkVersion();
        if (isRelease && entry.targetsDevRelease()) {
            entryMin++;
        }
        long effMin = Math.max(minSupportedSdk, entryMin);
        if (effMin > entry.getMaxSdkVersion()) {
            return null;
        }
        return new int[] {(int) effMin, entry.getMaxSdkVersion()};
    }

    /**
     * Returns the inclusive SDK range {@code [min, max]} on which a V3.x APK signer is selectable
     * on released or development builds, or {@code null} if empty.
     *
     * @param isRelease whether to evaluate selection on released ({@code "REL"}) builds rather than
     *     development builds
     * @return the inclusive {@code [min, max]} SDK range, or {@code null} if empty
     */
    private static int[] effectiveSignerRange(
            Result.V3SchemeSignerInfo signer, int schemeMinSdk, boolean isRelease) {
        long signerMin = signer.getMinSdkVersion();
        if (isRelease && signer.getSignerTargetsDevRelease()) {
            signerMin++;
        }
        long effMin = Math.max(schemeMinSdk, signerMin);
        if (effMin > signer.getMaxSdkVersion()) {
            return null;
        }
        return new int[] {(int) effMin, signer.getMaxSdkVersion()};
    }

    /**
     * Returns the inclusive SDK range on development builds for a V3.1 signer after subtracting any
     * boundary SDK superseded by a development-release V3.1 signer in {@code allV31Signers}, or
     * {@code null} if completely superseded.
     */
    private static int[] effectiveV31SignerRangeOnDev(
            Result.V3SchemeSignerInfo signer, List<Result.V3SchemeSignerInfo> allV31Signers) {
        int[] base = effectiveSignerRange(signer, MIN_SDK_WITH_V31_SUPPORT, /* isRelease= */ false);
        if (base == null || signer.getSignerTargetsDevRelease()) {
            return base;
        }
        int minSdk = base[0];
        int maxSdk = base[1];
        for (Result.V3SchemeSignerInfo other : allV31Signers) {
            if (!other.getSignerTargetsDevRelease()) {
                continue;
            }
            if (other.getMinSdkVersion() <= minSdk && other.getMaxSdkVersion() >= maxSdk) {
                return null;
            }
            if (other.getMinSdkVersion() <= maxSdk && other.getMaxSdkVersion() >= maxSdk) {
                maxSdk = other.getMinSdkVersion() - 1;
            }
        }
        return minSdk <= maxSdk ? new int[] {minSdk, maxSdk} : null;
    }

    private static int[] intersectRanges(int[] a, int[] b) {
        if (a == null || b == null) {
            return null;
        }
        int start = Math.max(a[0], b[0]);
        int end = Math.min(a[1], b[1]);
        return start <= end ? new int[] {start, end} : null;
    }

    /**
     * Returns {@code true} if the entry's released or development overlap falls within the
     * verifier's checked platform window {@code [minSdkVersion, maxSdkVersion]} on builds that
     * parse V4.2 extension entries (SDK &gt;= 38 on released builds or SDK &gt;= 37 on development
     * builds).
     *
     * @param relOverlap the inclusive overlap on released builds, or {@code null} if none
     * @param devOverlap the inclusive overlap on development builds, or {@code null} if none
     */
    private static boolean overlapsV42CheckedWindow(
            int[] relOverlap, int[] devOverlap, int minSdkVersion, int maxSdkVersion) {
        int relWindowMin = Math.max(minSdkVersion, AndroidSdkVersion.C + 1);
        if (relOverlap != null
                && Math.max(relWindowMin, relOverlap[0])
                        <= Math.min(maxSdkVersion, relOverlap[1])) {
            return true;
        }
        if (devOverlap != null) {
            int devWindowMin = Math.max(minSdkVersion, AndroidSdkVersion.C);
            return Math.max(devWindowMin, devOverlap[0]) <= Math.min(maxSdkVersion, devOverlap[1]);
        }
        return false;
    }

    private static void checkV4SingleSignerInfo(
            Result.V3SchemeSignerInfo v3Signer,
            Result.V4SchemeSignerInfo v4Signer,
            Result result) {
        checkV4SingleSignerInfo(
                v3Signer.mCerts, v3Signer.getContentDigests(), 3, v4Signer, result);
    }

    private static void checkV4SingleSignerInfo(
            Result.V2SchemeSignerInfo v2Signer,
            Result.V4SchemeSignerInfo v4Signer,
            Result result) {
        checkV4SingleSignerInfo(
                v2Signer.mCerts, v2Signer.getContentDigests(), 2, v4Signer, result);
    }

    private static void checkV4SingleSignerInfo(
            List<X509Certificate> apkSignerCerts,
            List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> apkContentDigests,
            int schemeVersion,
            Result.V4SchemeSignerInfo v4Signer,
            Result result) {
        List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> digestsFromV4 =
                v4Signer.getContentDigests();
        if (digestsFromV4.size() != 1) {
            result.addError(Issue.V4_SIG_UNEXPECTED_DIGESTS, digestsFromV4.size());
            if (digestsFromV4.isEmpty()) {
                return;
            }
        }
        byte[] digestFromV4 = digestsFromV4.get(0).getValue();
        checkV4Certificate(v4Signer.mCerts, apkSignerCerts, result);
        byte[] digestFromApk = pickBestDigestForV4(apkContentDigests);
        if (!Arrays.equals(digestFromV4, digestFromApk)) {
            result.addError(
                    Issue.V4_SIG_V2_V3_DIGESTS_MISMATCH,
                    schemeVersion,
                    toHex(digestFromApk),
                    toHex(digestFromV4));
        }
    }

    private static int findFirstSdkUsingClassicalDefaultSlot(
            Result result, int minSdkVersion, int maxSdkVersion) {
        int startSdk = Math.max(minSdkVersion, AndroidSdkVersion.N);
        if (startSdk > maxSdkVersion) {
            return -1;
        }
        List<int[]> coveredIntervals = new ArrayList<>();
        if (result.isVerifiedUsingV32Scheme() && result.getV32SchemeSigner() != null) {
            Result.V3SchemeSignerInfo pqc = result.getV32SchemeSigner().getPqcSignerInfo();
            if (pqc != null) {
                // When SIGNER_TARGETS_DEV_RELEASE_ATTR_ID is set on minSdkVersion X and a
                // classical V2/V3.0 signer covers released SDK X, devices on released SDK X
                // fall back to the classical default slot, so V3.2 only covers released SDKs
                // from X + 1 onward.
                int minReleased =
                        pqc.getMinSdkVersion()
                                + (pqc.getSignerTargetsDevRelease()
                                                && hasV2OrV30CoveringSdk(
                                                        result, pqc.getMinSdkVersion())
                                        ? 1
                                        : 0);
                int s = Math.max(MIN_SDK_WITH_V32_SUPPORT, minReleased);
                int e = pqc.getMaxSdkVersion();
                if (s <= e) {
                    coveredIntervals.add(new int[] {s, e});
                }
            }
        }
        if (result.isVerifiedUsingV31Scheme()) {
            for (Result.V3SchemeSignerInfo v31 : result.getV31SchemeSigners()) {
                int minReleased =
                        v31.getMinSdkVersion()
                                + (v31.getSignerTargetsDevRelease()
                                                && hasV2OrV30CoveringSdk(
                                                        result, v31.getMinSdkVersion())
                                        ? 1
                                        : 0);
                int s = Math.max(MIN_SDK_WITH_V31_SUPPORT, minReleased);
                int e = v31.getMaxSdkVersion();
                if (s <= e) {
                    coveredIntervals.add(new int[] {s, e});
                }
            }
        }
        int[] gap = findFirstUncoveredRange(startSdk, maxSdkVersion, coveredIntervals);
        return gap != null ? gap[0] : -1;
    }

    private static boolean hasV2OrV30CoveringSdk(Result result, int sdkVersion) {
        if (result.isVerifiedUsingV3Scheme()) {
            for (Result.V3SchemeSignerInfo v3 : result.getV3SchemeSigners()) {
                if (v3.getMinSdkVersion() <= sdkVersion && sdkVersion <= v3.getMaxSdkVersion()) {
                    return true;
                }
            }
            return false;
        }
        return result.isVerifiedUsingV2Scheme();
    }

    private static int[] findFirstUncoveredRange(
            int rangeMin, int rangeMax, List<int[]> intervals) {
        if (rangeMin > rangeMax) {
            return null;
        }
        List<int[]> sorted = new ArrayList<>();
        for (int[] iv : intervals) {
            if (iv[0] <= iv[1]) {
                sorted.add(iv);
            }
        }
        sorted.sort(
                (a, b) -> {
                    int cmp = Integer.compare(a[0], b[0]);
                    return cmp != 0 ? cmp : Integer.compare(a[1], b[1]);
                });
        long cursor = rangeMin;
        for (int[] iv : sorted) {
            if (iv[1] < cursor) {
                continue;
            }
            if (iv[0] > cursor) {
                int gapEnd = (int) Math.min((long) rangeMax, (long) iv[0] - 1L);
                return new int[] {(int) cursor, gapEnd};
            }
            cursor = Math.max(cursor, (long) iv[1] + 1L);
            if (cursor > rangeMax) {
                return null;
            }
        }
        if (cursor <= rangeMax) {
            return new int[] {(int) cursor, rangeMax};
        }
        return null;
    }

    private static void checkV4Signer(List<Result.V3SchemeSignerInfo> v3Signers,
            List<X509Certificate> v4Certs, byte[] digestFromV4, Result result) {
        if (v3Signers.size() != 1) {
            result.addError(Issue.V4_SIG_MULTIPLE_SIGNERS);
        }

        // Compare certificates.
        checkV4Certificate(v4Certs, v3Signers.get(0).mCerts, result);

        // Compare digests.
        final byte[] digestFromV3 = pickBestDigestForV4(v3Signers.get(0).getContentDigests());
        if (!Arrays.equals(digestFromV4, digestFromV3)) {
            result.addError(Issue.V4_SIG_V2_V3_DIGESTS_MISMATCH, 3, toHex(digestFromV3),
                    toHex(digestFromV4));
        }
    }

    private static void checkV4Certificate(List<X509Certificate> v4Certs,
            List<X509Certificate> v2v3Certs, Result result) {
        try {
            byte[] v4Cert = v4Certs.get(0).getEncoded();
            byte[] cert = v2v3Certs.get(0).getEncoded();
            if (!Arrays.equals(cert, v4Cert)) {
                result.addError(Issue.V4_SIG_V2_V3_SIGNERS_MISMATCH);
            }
        } catch (CertificateEncodingException e) {
            throw new RuntimeException("Failed to encode APK signer cert", e);
        }
    }

    private static byte[] pickBestDigestForV4(
            List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> contentDigests) {
        Map<ContentDigestAlgorithm, byte[]> apkContentDigests = new HashMap<>();
        collectApkContentDigests(contentDigests, apkContentDigests);
        return ApkSigningBlockUtils.pickBestDigestForV4(apkContentDigests);
    }

    private static Map<ContentDigestAlgorithm, byte[]> getApkContentDigestsFromSigningSchemeResult(
            ApkSigningBlockUtils.Result apkSigningSchemeResult) {
        Map<ContentDigestAlgorithm, byte[]> apkContentDigests = new HashMap<>();
        for (ApkSigningBlockUtils.Result.SignerInfo signerInfo : apkSigningSchemeResult.signers) {
            collectApkContentDigests(signerInfo.contentDigests, apkContentDigests);
        }
        return apkContentDigests;
    }

    private static Map<ContentDigestAlgorithm, byte[]> getApkContentDigestFromV1SigningScheme(
            List<CentralDirectoryRecord> cdRecords,
            DataSource apk,
            ApkUtils.ZipSections zipSections)
            throws IOException, ApkFormatException {
        CentralDirectoryRecord manifestCdRecord = null;
        Map<ContentDigestAlgorithm, byte[]> v1ContentDigest = new EnumMap<>(
                ContentDigestAlgorithm.class);
        for (CentralDirectoryRecord cdRecord : cdRecords) {
            if (MANIFEST_ENTRY_NAME.equals(cdRecord.getName())) {
                manifestCdRecord = cdRecord;
                break;
            }
        }
        if (manifestCdRecord == null) {
            // No JAR signing manifest file found. For SourceStamp verification, returning an empty
            // digest is enough since this would affect the final digest signed by the stamp, and
            // thus an empty digest will invalidate that signature.
            return v1ContentDigest;
        }
        try {
            byte[] manifestBytes =
                    LocalFileRecord.getUncompressedData(
                            apk, manifestCdRecord, zipSections.getZipCentralDirectoryOffset());
            v1ContentDigest.put(
                    ContentDigestAlgorithm.SHA256, computeSha256DigestBytes(manifestBytes));
            return v1ContentDigest;
        } catch (ZipFormatException e) {
            throw new ApkFormatException("Failed to read APK", e);
        }
    }

    private static void collectApkContentDigests(
            List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> contentDigests,
            Map<ContentDigestAlgorithm, byte[]> apkContentDigests) {
        for (ApkSigningBlockUtils.Result.SignerInfo.ContentDigest contentDigest : contentDigests) {
            SignatureAlgorithm signatureAlgorithm =
                    SignatureAlgorithm.findById(contentDigest.getSignatureAlgorithmId());
            if (signatureAlgorithm == null) {
                continue;
            }
            ContentDigestAlgorithm contentDigestAlgorithm =
                    signatureAlgorithm.getContentDigestAlgorithm();
            apkContentDigests.put(contentDigestAlgorithm, contentDigest.getValue());
        }

    }

    private static ByteBuffer getAndroidManifestFromApk(
            DataSource apk, ApkUtils.ZipSections zipSections)
            throws IOException, ApkFormatException {
        List<CentralDirectoryRecord> cdRecords =
                V1SchemeVerifier.parseZipCentralDirectory(apk, zipSections);
        try {
            return ApkSigner.getAndroidManifestFromApk(
                    cdRecords,
                    apk.slice(0, zipSections.getZipCentralDirectoryOffset()));
        } catch (ZipFormatException e) {
            throw new ApkFormatException("Failed to read AndroidManifest.xml", e);
        }
    }

    private static int getMinimumSignatureSchemeVersionForTargetSdk(int targetSdkVersion) {
        if (targetSdkVersion >= AndroidSdkVersion.R) {
            return VERSION_APK_SIGNATURE_SCHEME_V2;
        }
        return VERSION_JAR_SIGNATURE_SCHEME;
    }

    /**
     * Returns the minimum Android platform SDK version that supports the specified {@code
     * signatureSchemeVersion}.
     */
    private static int getMinimumSupportedSdkVersionForScheme(int signatureSchemeVersion) {
        switch (signatureSchemeVersion) {
            case VERSION_JAR_SIGNATURE_SCHEME:
                return 1;
            case VERSION_APK_SIGNATURE_SCHEME_V2:
                return AndroidSdkVersion.N;
            case VERSION_APK_SIGNATURE_SCHEME_V3:
                return AndroidSdkVersion.P;
            case VERSION_APK_SIGNATURE_SCHEME_V31:
                return MIN_SDK_WITH_V31_SUPPORT;
            case VERSION_APK_SIGNATURE_SCHEME_V32:
                return MIN_SDK_WITH_V32_SUPPORT;
            default:
                return Integer.MAX_VALUE;
        }
    }

    /**
     * Returns whether any of the specified {@code foundSchemeIds} is supported by a platform
     * version that is less than or equal to {@code minSdkVersion}.
     */
    private static boolean isAnySignatureSchemeSupportedForMinSdkVersion(
            Set<Integer> foundSchemeIds, int minSdkVersion) {
        for (int schemeId : foundSchemeIds) {
            if (getMinimumSupportedSdkVersionForScheme(schemeId) <= minSdkVersion) {
                return true;
            }
        }
        return false;
    }

    /**
     * Result of verifying an APKs signatures. The APK can be considered verified iff
     * {@link #isVerified()} returns {@code true}.
     */
    public static class Result {
        private final List<IssueWithParams> mErrors = new ArrayList<>();
        private final List<IssueWithParams> mWarnings = new ArrayList<>();
        private final List<X509Certificate> mSignerCerts = new ArrayList<>();
        private final List<V1SchemeSignerInfo> mV1SchemeSigners = new ArrayList<>();
        private final List<V1SchemeSignerInfo> mV1SchemeIgnoredSigners = new ArrayList<>();
        private final List<V2SchemeSignerInfo> mV2SchemeSigners = new ArrayList<>();
        private final List<V3SchemeSignerInfo> mV3SchemeSigners = new ArrayList<>();
        private final List<V3SchemeSignerInfo> mV31SchemeSigners = new ArrayList<>();
        private final List<V4SchemeSignerInfo> mV4SchemeSigners = new ArrayList<>();
        private final List<V42EntryInfo> mV42Entries = new ArrayList<>();
        private SourceStampInfo mSourceStampInfo;
        private V32SchemeSignerInfo mV32SchemeSigner;

        private boolean mVerified;
        private boolean mVerifiedUsingV1Scheme;
        private boolean mVerifiedUsingV2Scheme;
        private boolean mVerifiedUsingV3Scheme;
        private boolean mVerifiedUsingV31Scheme;
        private boolean mVerifiedUsingV32Scheme;
        private boolean mVerifiedUsingV4Scheme;
        private boolean mVerifiedUsingV42ExtensionRegion;
        private boolean mV4DefaultSignerIsPlaceholder;
        private boolean mSourceStampVerified;
        private boolean mWarningsAsErrors;
        private SigningCertificateLineage mSigningCertificateLineage;

        /**
         * Returns {@code true} if the APK's signatures verified.
         */
        public boolean isVerified() {
            return mVerified;
        }

        private void setVerified() {
            mVerified = true;
        }

        /**
         * Returns {@code true} if the APK's JAR signatures verified.
         */
        public boolean isVerifiedUsingV1Scheme() {
            return mVerifiedUsingV1Scheme;
        }

        /**
         * Returns {@code true} if the APK's APK Signature Scheme v2 signatures verified.
         */
        public boolean isVerifiedUsingV2Scheme() {
            return mVerifiedUsingV2Scheme;
        }

        /**
         * Returns {@code true} if the APK's APK Signature Scheme v3 signature verified.
         */
        public boolean isVerifiedUsingV3Scheme() {
            return mVerifiedUsingV3Scheme;
        }

        /**
         * Returns {@code true} if the APK's APK Signature Scheme v3.1 signature verified.
         */
        public boolean isVerifiedUsingV31Scheme() {
            return mVerifiedUsingV31Scheme;
        }

        /** Returns {@code true} if the APK's APK Signature Scheme v3.2 signature verified. */
        public boolean isVerifiedUsingV32Scheme() {
            return mVerifiedUsingV32Scheme;
        }

        /**
         * Returns {@code true} if the APK's APK Signature Scheme v4 signature verified.
         */
        public boolean isVerifiedUsingV4Scheme() {
            return mVerifiedUsingV4Scheme;
        }

        /**
         * Returns {@code true} if the APK's APK Signature Scheme v4 signature verified and at least
         * one verified v4.2 extension entry matched an active APK Signing Block signer.
         */
        public boolean isVerifiedUsingV42ExtensionRegion() {
            return mVerifiedUsingV4Scheme
                    && mVerifiedUsingV42ExtensionRegion
                    && !containsErrors();
        }

        /**
         * Returns {@code true} if the APK's APK Signature Scheme v4 default signer slot holds the
         * placeholder record (algorithm ID {@code 0}).
         */
        public boolean isV4DefaultSignerPlaceholder() {
            return mV4DefaultSignerIsPlaceholder;
        }

        /**
         * Returns {@code true} if the APK's SourceStamp signature verified.
         */
        public boolean isSourceStampVerified() {
            return mSourceStampVerified;
        }

        /**
         * Returns the verified signers' certificates, one per signer.
         */
        public List<X509Certificate> getSignerCertificates() {
            return mSignerCerts;
        }

        private void addSignerCertificate(X509Certificate cert) {
            mSignerCerts.add(cert);
        }

        /**
         * Returns information about JAR signers associated with the APK's signature. These are the
         * signers used by Android.
         *
         * @see #getV1SchemeIgnoredSigners()
         */
        public List<V1SchemeSignerInfo> getV1SchemeSigners() {
            return mV1SchemeSigners;
        }

        /**
         * Returns information about JAR signers ignored by the APK's signature verification
         * process. These signers are ignored by Android. However, each signer's errors or warnings
         * will contain information about why they are ignored.
         *
         * @see #getV1SchemeSigners()
         */
        public List<V1SchemeSignerInfo> getV1SchemeIgnoredSigners() {
            return mV1SchemeIgnoredSigners;
        }

        /**
         * Returns information about APK Signature Scheme v2 signers associated with the APK's
         * signature.
         */
        public List<V2SchemeSignerInfo> getV2SchemeSigners() {
            return mV2SchemeSigners;
        }

        /**
         * Returns information about APK Signature Scheme v3 signers associated with the APK's
         * signature.
         *
         * <note> Multiple signers represent different targeted platform versions, not
         * a signing identity of multiple signers.  APK Signature Scheme v3 only supports single
         * signer identities.</note>
         */
        public List<V3SchemeSignerInfo> getV3SchemeSigners() {
            return mV3SchemeSigners;
        }

        /**
         * Returns information about APK Signature Scheme v3.1 signers associated with the APK's
         * signature.
         *
         * <note> Multiple signers represent different targeted platform versions, not
         * a signing identity of multiple signers.  APK Signature Scheme v3.1 only supports single
         * signer identities.</note>
         */
        public List<V3SchemeSignerInfo> getV31SchemeSigners() {
            return mV31SchemeSigners;
        }

        /**
         * Returns information about the APK Signature Scheme v3.2 signer associated with the APK's
         * signature.
         *
         * <p><note> The v3.2 signature scheme only supports a single signer consisting of a
         * classical and PQC signer, so only a single instance of the {@link V32SchemeSignerInfo}
         * class is returned.</note>
         */
        public V32SchemeSignerInfo getV32SchemeSigner() {
            return mV32SchemeSigner;
        }

        /**
         * Returns information about APK Signature Scheme v4 signers associated with the APK's
         * signature.
         */
        public List<V4SchemeSignerInfo> getV4SchemeSigners() {
            return mV4SchemeSigners;
        }

        /**
         * Returns information about APK Signature Scheme v4.2 extension entries associated with the
         * APK's v4 signature.
         */
        public List<V42EntryInfo> getV42Entries() {
            return mV42Entries;
        }

        /**
         * Returns information about SourceStamp associated with the APK's signature.
         */
        public SourceStampInfo getSourceStampInfo() {
            return mSourceStampInfo;
        }

        /**
         * Returns the combined SigningCertificateLineage associated with this APK's APK Signature
         * Scheme v3 signing block.
         */
        public SigningCertificateLineage getSigningCertificateLineage() {
            return mSigningCertificateLineage;
        }

        void addError(Issue msg, Object... parameters) {
            mErrors.add(new IssueWithParams(msg, parameters));
        }

        void addWarning(Issue msg, Object... parameters) {
            mWarnings.add(new IssueWithParams(msg, parameters));
        }

        /**
         * Sets whether warnings should be treated as errors.
         */
        void setWarningsAsErrors(boolean value) {
            mWarningsAsErrors = value;
        }

        /**
         * Returns errors encountered while verifying the APK's signatures.
         */
        public List<IssueWithParams> getErrors() {
            if (!mWarningsAsErrors) {
                return mErrors;
            } else {
                List<IssueWithParams> allErrors = new ArrayList<>();
                allErrors.addAll(mErrors);
                allErrors.addAll(mWarnings);
                return allErrors;
            }
        }

        /**
         * Returns warnings encountered while verifying the APK's signatures.
         */
        public List<IssueWithParams> getWarnings() {
            return mWarnings;
        }

        private void mergeFrom(V1SchemeVerifier.Result source) {
            mVerifiedUsingV1Scheme = source.verified;
            mErrors.addAll(source.getErrors());
            mWarnings.addAll(source.getWarnings());
            for (V1SchemeVerifier.Result.SignerInfo signer : source.signers) {
                mV1SchemeSigners.add(new V1SchemeSignerInfo(signer));
            }
            for (V1SchemeVerifier.Result.SignerInfo signer : source.ignoredSigners) {
                mV1SchemeIgnoredSigners.add(new V1SchemeSignerInfo(signer));
            }
        }

        private void mergeFrom(ApkSigResult source) {
            switch (source.signatureSchemeVersion) {
                case VERSION_SOURCE_STAMP:
                    mSourceStampVerified = source.verified;
                    if (!source.mSigners.isEmpty()) {
                        mSourceStampInfo = new SourceStampInfo(source.mSigners.get(0));
                    }
                    break;
                default:
                    throw new IllegalArgumentException(
                            "Unknown ApkSigResult Signing Block Scheme Id "
                                    + source.signatureSchemeVersion);
            }
        }

        private void mergeFrom(ApkSigningBlockUtils.Result source) {
            if (source == null) {
                return;
            }
            if (source.containsErrors()) {
                mErrors.addAll(source.getErrors());
            }
            if (source.containsWarnings()) {
                mWarnings.addAll(source.getWarnings());
            }
            switch (source.signatureSchemeVersion) {
                case VERSION_APK_SIGNATURE_SCHEME_V2:
                    mVerifiedUsingV2Scheme = source.verified;
                    for (ApkSigningBlockUtils.Result.SignerInfo signer : source.signers) {
                        mV2SchemeSigners.add(new V2SchemeSignerInfo(signer));
                    }
                    break;
                case VERSION_APK_SIGNATURE_SCHEME_V3:
                    mVerifiedUsingV3Scheme = source.verified;
                    for (ApkSigningBlockUtils.Result.SignerInfo signer : source.signers) {
                        mV3SchemeSigners.add(new V3SchemeSignerInfo(signer));
                    }
                    // Do not overwrite a previously set lineage from a v3.1 signing block.
                    if (mSigningCertificateLineage == null) {
                        mSigningCertificateLineage = source.signingCertificateLineage;
                    }
                    break;
                case VERSION_APK_SIGNATURE_SCHEME_V31:
                    mVerifiedUsingV31Scheme = source.verified;
                    for (ApkSigningBlockUtils.Result.SignerInfo signer : source.signers) {
                        mV31SchemeSigners.add(new V3SchemeSignerInfo(signer));
                    }
                    mSigningCertificateLineage = source.signingCertificateLineage;
                    break;
                case VERSION_APK_SIGNATURE_SCHEME_V32:
                    mVerifiedUsingV32Scheme = source.verified;
                    verifyAndMergeV32Result(source);
                    break;
                case VERSION_APK_SIGNATURE_SCHEME_V4:
                    mVerifiedUsingV4Scheme = source.verified;
                    mV4DefaultSignerIsPlaceholder = source.isDefaultSignerPlaceholder;
                    for (ApkSigningBlockUtils.Result.SignerInfo signer : source.signers) {
                        mV4SchemeSigners.add(new V4SchemeSignerInfo(signer));
                    }
                    for (ApkSigningBlockUtils.Result.V42EntryInfo entry : source.v42Entries) {
                        mV42Entries.add(new V42EntryInfo(entry));
                    }
                    break;
                case VERSION_SOURCE_STAMP:
                    mSourceStampVerified = source.verified;
                    if (!source.signers.isEmpty()) {
                        mSourceStampInfo = new SourceStampInfo(source.signers.get(0));
                    }
                    break;
                default:
                    throw new IllegalArgumentException("Unknown Signing Block Scheme Id");
            }
        }

        /**
         * Verifies that the provided {@code source} result meets the requirements of the v3.2
         * signature scheme; if all requirements are met, the result will be marked as verified with
         * the v3.2 scheme.
         */
        private void verifyAndMergeV32Result(ApkSigningBlockUtils.Result source) {
            // Verify there are exactly two signers in the result.
            int numV32Signers = source.signers.size();
            if (numV32Signers != 2) {
                addError(Issue.V32_MISSING_DUAL_SIGNERS, numV32Signers);
                return;
            }
            ApkSigningBlockUtils.Result.SignerInfo signerInfo1 = source.signers.get(0);
            ApkSigningBlockUtils.Result.SignerInfo signerInfo2 = source.signers.get(1);

            // Attempt a best case effort to determine the type of the signer since an error parsing
            // a signer could result in the certs being null / empty.
            boolean isSigner1Pqc = false;
            if (signerInfo1.certs != null && !signerInfo1.certs.isEmpty()) {
                isSigner1Pqc = ApkSigningBlockUtils.isPqcSigner(signerInfo1.certs);
            }
            boolean isSigner2Pqc = false;
            if (signerInfo2.certs != null && !signerInfo2.certs.isEmpty()) {
                isSigner2Pqc = ApkSigningBlockUtils.isPqcSigner(signerInfo2.certs);
            }
            // Verify no errors were reported for either of the signers.
            // If one of the signers failed to verify, it may be due to a provider with PQC support
            // not being available.
            boolean signer1ContainsErrors = signerInfo1.containsErrors();
            boolean signer2ContainsErrors = signerInfo2.containsErrors();
            if (signer1ContainsErrors || signer2ContainsErrors) {
                V3SchemeSignerInfo classicalInfo = null;
                V3SchemeSignerInfo pqcInfo = null;
                // As long as at least one signer could be parsed, assign the signers based on the
                // results from that signer.
                if (signerInfo1.certs != null && !signerInfo1.certs.isEmpty()) {
                    classicalInfo = isSigner1Pqc ? new V3SchemeSignerInfo(signerInfo2)
                            : new V3SchemeSignerInfo(signerInfo1);
                    pqcInfo = isSigner1Pqc ? new V3SchemeSignerInfo(signerInfo1)
                            : new V3SchemeSignerInfo(signerInfo2);
                } else if (signerInfo2.certs != null && !signerInfo2.certs.isEmpty()) {
                    classicalInfo = isSigner2Pqc ? new V3SchemeSignerInfo(signerInfo1)
                            : new V3SchemeSignerInfo(signerInfo2);
                    pqcInfo = isSigner2Pqc ? new V3SchemeSignerInfo(signerInfo2)
                            : new V3SchemeSignerInfo(signerInfo1);
                } else {
                    // Neither signer returned certs, since an error parsing PQC is more likely,
                    // assume the signer with the error is the PQC signer. If both have errors,
                    // assume the first is classical; callers should note that errors from the
                    // signers can result in unreliable results from the V32SchemeInfo signer APIs.
                    if ((signer1ContainsErrors && signer2ContainsErrors) || signer2ContainsErrors) {
                        classicalInfo = new V3SchemeSignerInfo(signerInfo1);
                        pqcInfo = new V3SchemeSignerInfo(signerInfo2);
                    } else {
                        classicalInfo = new V3SchemeSignerInfo(signerInfo2);
                        pqcInfo = new V3SchemeSignerInfo(signerInfo1);
                    }
                }
                mV32SchemeSigner = new V32SchemeSignerInfo(classicalInfo, pqcInfo);
                addError(Issue.V32_HYBRID_SIGNER_ERROR);
                return;
            }

            // Verify one classical and one PQC signer were found; since there were no errors, the
            // certs were available and the type of both signers could be determined above.
            if (isSigner1Pqc == isSigner2Pqc) {
                addError(Issue.V32_INCORRECT_ALGORITHM_PAIR, isSigner1Pqc ? "PQC" : "classical");
                // Construct the V32SchemeSignerInfo so the caller can inspect the details of the
                // signers in the hybrid block if required. The getXSignerInfo APIs indicate if a
                // problem is found with both signers, the first signer is set as the classical
                // signer.
                V3SchemeSignerInfo v3Signer1 = new V3SchemeSignerInfo(signerInfo1);
                V3SchemeSignerInfo v3Signer2 = new V3SchemeSignerInfo(signerInfo2);
                mV32SchemeSigner = new V32SchemeSignerInfo(v3Signer1, v3Signer2);
                return;
            }
            ApkSigningBlockUtils.Result.SignerInfo classicalSigner =
                    isSigner1Pqc ? signerInfo2 : signerInfo1;
            ApkSigningBlockUtils.Result.SignerInfo pqcSigner =
                    isSigner1Pqc ? signerInfo1 : signerInfo2;
            // Construct the V32SchemeSignerInfo instance now so that it is available for the caller
            // to inspect additional details if any errors are encountered below.
            V3SchemeSignerInfo classicalInfo = new V3SchemeSignerInfo(classicalSigner);
            V3SchemeSignerInfo pqcInfo = new V3SchemeSignerInfo(pqcSigner);
            mV32SchemeSigner = new V32SchemeSignerInfo(classicalInfo, pqcInfo);

            // Verify both signers target the same SDK ranges.
            if (classicalSigner.minSdkVersion != pqcSigner.minSdkVersion
                    || classicalSigner.maxSdkVersion != pqcSigner.maxSdkVersion) {
                addError(
                        Issue.V32_SIG_INCONSISTENT_SDK_TARGETING,
                        classicalSigner.minSdkVersion,
                        classicalSigner.maxSdkVersion,
                        pqcSigner.minSdkVersion,
                        pqcSigner.maxSdkVersion);
                return;
            }

            // Verify both signers have the exact same signing history up through the current
            // signer.
            SigningCertificateLineage classicalLineage = classicalSigner.signingCertificateLineage;
            SigningCertificateLineage pqcLineage = pqcSigner.signingCertificateLineage;
            if ((classicalLineage == null) != (pqcLineage == null)) {
                addError(
                        Issue.V32_SIG_LINEAGE_MISMATCH_NUMBER_OF_CERTS,
                        classicalLineage != null ? classicalLineage.size() : 0,
                        pqcLineage != null ? pqcLineage.size() : 0);
                return;
            }
            if (classicalLineage != null) {
                List<X509Certificate> classicalCerts = classicalLineage.getCertificatesInLineage();
                List<X509Certificate> pqcCerts = pqcLineage.getCertificatesInLineage();
                if (classicalCerts.size() != pqcCerts.size()) {
                    addError(
                            Issue.V32_SIG_LINEAGE_MISMATCH_NUMBER_OF_CERTS,
                            classicalLineage.size(),
                            pqcLineage.size());
                    return;
                }
                try {
                    for (int i = 0; i < classicalCerts.size() - 1; i++) {
                        X509Certificate classicalCert = classicalCerts.get(i);
                        X509Certificate pqcCert = pqcCerts.get(i);
                        byte[] classicalCertBytes = classicalCert.getEncoded();
                        byte[] pqcCertBytes = pqcCert.getEncoded();
                        if (!Arrays.equals(classicalCertBytes, pqcCertBytes)) {
                            addError(
                                    Issue.V32_SIG_LINEAGE_MISMATCH_IN_HISTORY,
                                    i,
                                    classicalCert.getSubjectDN(),
                                    pqcCert.getSubjectDN());
                            return;
                        }
                        SigningCertificateLineage.SignerCapabilities classicalCapabilities =
                                classicalLineage.getSignerCapabilities(classicalCert);
                        SigningCertificateLineage.SignerCapabilities pqcCapabilities =
                                pqcLineage.getSignerCapabilities(pqcCert);
                        if (!classicalCapabilities.equals(pqcCapabilities)) {
                            addError(Issue.V32_SIG_LINEAGE_MISMATCH_IN_CAPABILITIES, i);
                        }
                    }
                } catch (CertificateEncodingException e) {
                    addError(Issue.V32_SIG_LINEAGE_MALFORMED_CERT, e.getMessage());
                }
            }
        }

        /**
         * Returns {@code true} if an error was encountered while verifying the APK. Any error
         * prevents the APK from being considered verified.
         */
        public boolean containsErrors() {
            if (!mErrors.isEmpty()) {
                return true;
            }
            if (mWarningsAsErrors && !mWarnings.isEmpty()) {
                return true;
            }
            if (!mV1SchemeSigners.isEmpty()) {
                for (V1SchemeSignerInfo signer : mV1SchemeSigners) {
                    if (signer.containsErrors()) {
                        return true;
                    }
                    if (mWarningsAsErrors && !signer.getWarnings().isEmpty()) {
                        return true;
                    }
                }
            }
            if (!mV2SchemeSigners.isEmpty()) {
                for (V2SchemeSignerInfo signer : mV2SchemeSigners) {
                    if (signer.containsErrors()) {
                        return true;
                    }
                    if (mWarningsAsErrors && !signer.getWarnings().isEmpty()) {
                        return true;
                    }
                }
            }
            if (!mV3SchemeSigners.isEmpty()) {
                for (V3SchemeSignerInfo signer : mV3SchemeSigners) {
                    if (signer.containsErrors()) {
                        return true;
                    }
                    if (mWarningsAsErrors && !signer.getWarnings().isEmpty()) {
                        return true;
                    }
                }
            }
            if (!mV31SchemeSigners.isEmpty()) {
                for (V3SchemeSignerInfo signer : mV31SchemeSigners) {
                    if (signer.containsErrors()) {
                        return true;
                    }
                    if (mWarningsAsErrors && !signer.getWarnings().isEmpty()) {
                        return true;
                    }
                }
            }
            if (!mV4SchemeSigners.isEmpty()) {
                for (V4SchemeSignerInfo signer : mV4SchemeSigners) {
                    if (signer.containsErrors()) {
                        return true;
                    }
                    if (mWarningsAsErrors && !signer.getWarnings().isEmpty()) {
                        return true;
                    }
                }
            }
            if (!mV42Entries.isEmpty()) {
                for (V42EntryInfo entry : mV42Entries) {
                    for (V4SchemeSignerInfo signer : entry.getSigners()) {
                        if (signer.containsErrors()) {
                            return true;
                        }
                        if (mWarningsAsErrors && !signer.getWarnings().isEmpty()) {
                            return true;
                        }
                    }
                }
            }
            if (mSourceStampInfo != null) {
                if (mSourceStampInfo.containsErrors()) {
                    return true;
                }
                if (mWarningsAsErrors && !mSourceStampInfo.getWarnings().isEmpty()) {
                    return true;
                }
            }

            return false;
        }

        /**
         * Returns all errors for this result, including any errors from signature scheme signers
         * and the source stamp.
         */
        public List<IssueWithParams> getAllErrors() {
            List<IssueWithParams> errors = new ArrayList<>();
            errors.addAll(mErrors);
            if (mWarningsAsErrors) {
                errors.addAll(mWarnings);
            }
            if (!mV1SchemeSigners.isEmpty()) {
                for (V1SchemeSignerInfo signer : mV1SchemeSigners) {
                    errors.addAll(signer.mErrors);
                    if (mWarningsAsErrors) {
                        errors.addAll(signer.getWarnings());
                    }
                }
            }
            if (!mV2SchemeSigners.isEmpty()) {
                for (V2SchemeSignerInfo signer : mV2SchemeSigners) {
                    errors.addAll(signer.mErrors);
                    if (mWarningsAsErrors) {
                        errors.addAll(signer.getWarnings());
                    }
                }
            }
            if (!mV3SchemeSigners.isEmpty()) {
                for (V3SchemeSignerInfo signer : mV3SchemeSigners) {
                    errors.addAll(signer.mErrors);
                    if (mWarningsAsErrors) {
                        errors.addAll(signer.getWarnings());
                    }
                }
            }
            if (!mV31SchemeSigners.isEmpty()) {
                for (V3SchemeSignerInfo signer : mV31SchemeSigners) {
                    errors.addAll(signer.mErrors);
                    if (mWarningsAsErrors) {
                        errors.addAll(signer.getWarnings());
                    }
                }
            }
            if (!mV4SchemeSigners.isEmpty()) {
                for (V4SchemeSignerInfo signer : mV4SchemeSigners) {
                    errors.addAll(signer.mErrors);
                    if (mWarningsAsErrors) {
                        errors.addAll(signer.getWarnings());
                    }
                }
            }
            if (!mV42Entries.isEmpty()) {
                for (V42EntryInfo entry : mV42Entries) {
                    for (V4SchemeSignerInfo signer : entry.getSigners()) {
                        errors.addAll(signer.mErrors);
                        if (mWarningsAsErrors) {
                            errors.addAll(signer.getWarnings());
                        }
                    }
                }
            }
            if (mSourceStampInfo != null) {
                errors.addAll(mSourceStampInfo.getErrors());
                if (mWarningsAsErrors) {
                    errors.addAll(mSourceStampInfo.getWarnings());
                }
            }
            return errors;
        }

        /**
         * Information about a JAR signer associated with the APK's signature.
         */
        public static class V1SchemeSignerInfo {
            private final String mName;
            private final List<X509Certificate> mCertChain;
            private final String mSignatureBlockFileName;
            private final String mSignatureFileName;

            private final List<IssueWithParams> mErrors;
            private final List<IssueWithParams> mWarnings;

            private V1SchemeSignerInfo(V1SchemeVerifier.Result.SignerInfo result) {
                mName = result.name;
                mCertChain = result.certChain;
                mSignatureBlockFileName = result.signatureBlockFileName;
                mSignatureFileName = result.signatureFileName;
                mErrors = result.getErrors();
                mWarnings = result.getWarnings();
            }

            /**
             * Returns a user-friendly name of the signer.
             */
            public String getName() {
                return mName;
            }

            /**
             * Returns the name of the JAR entry containing this signer's JAR signature block file.
             */
            public String getSignatureBlockFileName() {
                return mSignatureBlockFileName;
            }

            /**
             * Returns the name of the JAR entry containing this signer's JAR signature file.
             */
            public String getSignatureFileName() {
                return mSignatureFileName;
            }

            /**
             * Returns this signer's signing certificate or {@code null} if not available. The
             * certificate is guaranteed to be available if no errors were encountered during
             * verification (see {@link #containsErrors()}.
             *
             * <p>This certificate contains the signer's public key.
             */
            public X509Certificate getCertificate() {
                return mCertChain.isEmpty() ? null : mCertChain.get(0);
            }

            /**
             * Returns the certificate chain for the signer's public key. The certificate containing
             * the public key is first, followed by the certificate (if any) which issued the
             * signing certificate, and so forth. An empty list may be returned if an error was
             * encountered during verification (see {@link #containsErrors()}).
             */
            public List<X509Certificate> getCertificateChain() {
                return mCertChain;
            }

            /**
             * Returns {@code true} if an error was encountered while verifying this signer's JAR
             * signature. Any error prevents the signer's signature from being considered verified.
             */
            public boolean containsErrors() {
                return !mErrors.isEmpty();
            }

            /**
             * Returns errors encountered while verifying this signer's JAR signature. Any error
             * prevents the signer's signature from being considered verified.
             */
            public List<IssueWithParams> getErrors() {
                return mErrors;
            }

            /**
             * Returns warnings encountered while verifying this signer's JAR signature. Warnings
             * do not prevent the signer's signature from being considered verified.
             */
            public List<IssueWithParams> getWarnings() {
                return mWarnings;
            }

            private void addError(Issue msg, Object... parameters) {
                mErrors.add(new IssueWithParams(msg, parameters));
            }
        }

        /**
         * Information about an APK Signature Scheme v2 signer associated with the APK's signature.
         */
        public static class V2SchemeSignerInfo {
            private final int mIndex;
            private final List<X509Certificate> mCerts;

            private final List<IssueWithParams> mErrors;
            private final List<IssueWithParams> mWarnings;
            private final List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest>
                    mContentDigests;

            private V2SchemeSignerInfo(ApkSigningBlockUtils.Result.SignerInfo result) {
                mIndex = result.index;
                mCerts = result.certs;
                mErrors = result.getErrors();
                mWarnings = result.getWarnings();
                mContentDigests = result.contentDigests;
            }

            /**
             * Returns this signer's {@code 0}-based index in the list of signers contained in the
             * APK's APK Signature Scheme v2 signature.
             */
            public int getIndex() {
                return mIndex;
            }

            /**
             * Returns this signer's signing certificate or {@code null} if not available. The
             * certificate is guaranteed to be available if no errors were encountered during
             * verification (see {@link #containsErrors()}.
             *
             * <p>This certificate contains the signer's public key.
             */
            public X509Certificate getCertificate() {
                return mCerts.isEmpty() ? null : mCerts.get(0);
            }

            /**
             * Returns this signer's certificates. The first certificate is for the signer's public
             * key. An empty list may be returned if an error was encountered during verification
             * (see {@link #containsErrors()}).
             */
            public List<X509Certificate> getCertificates() {
                return mCerts;
            }

            private void addError(Issue msg, Object... parameters) {
                mErrors.add(new IssueWithParams(msg, parameters));
            }

            public boolean containsErrors() {
                return !mErrors.isEmpty();
            }

            public List<IssueWithParams> getErrors() {
                return mErrors;
            }

            public List<IssueWithParams> getWarnings() {
                return mWarnings;
            }

            public List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> getContentDigests() {
                return mContentDigests;
            }
        }

        /**
         * Information about an APK Signature Scheme v3 signer associated with the APK's signature.
         */
        public static class V3SchemeSignerInfo {
            private final int mIndex;
            private final List<X509Certificate> mCerts;

            private final List<IssueWithParams> mErrors;
            private final List<IssueWithParams> mWarnings;
            private final List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest>
                    mContentDigests;
            private final int mMinSdkVersion;
            private final int mMaxSdkVersion;
            private final boolean mSignerTargetsDevRelease;
            private final SigningCertificateLineage mSigningCertificateLineage;

            private V3SchemeSignerInfo(ApkSigningBlockUtils.Result.SignerInfo result) {
                mIndex = result.index;
                mCerts = result.certs;
                mErrors = result.getErrors();
                mWarnings = result.getWarnings();
                mContentDigests = result.contentDigests;
                mMinSdkVersion = result.minSdkVersion;
                mMaxSdkVersion = result.maxSdkVersion;
                mSigningCertificateLineage = result.signingCertificateLineage;
                mSignerTargetsDevRelease =
                        result.additionalAttributes.stream()
                                .mapToInt(attribute -> attribute.getId())
                                .anyMatch(
                                        attrId ->
                                                attrId
                                                        == V3SchemeConstants
                                                                .SIGNER_TARGETS_DEV_RELEASE_ATTR_ID);
            }

            /**
             * Returns this signer's {@code 0}-based index in the list of signers contained in the
             * APK's APK Signature Scheme v3 signature.
             */
            public int getIndex() {
                return mIndex;
            }

            /**
             * Returns this signer's signing certificate or {@code null} if not available. The
             * certificate is guaranteed to be available if no errors were encountered during
             * verification (see {@link #containsErrors()}.
             *
             * <p>This certificate contains the signer's public key.
             */
            public X509Certificate getCertificate() {
                return mCerts.isEmpty() ? null : mCerts.get(0);
            }

            /**
             * Returns this signer's certificates. The first certificate is for the signer's public
             * key. An empty list may be returned if an error was encountered during verification
             * (see {@link #containsErrors()}).
             */
            public List<X509Certificate> getCertificates() {
                return mCerts;
            }

            public boolean containsErrors() {
                return !mErrors.isEmpty();
            }

            public List<IssueWithParams> getErrors() {
                return mErrors;
            }

            public List<IssueWithParams> getWarnings() {
                return mWarnings;
            }

            public List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> getContentDigests() {
                return mContentDigests;
            }

            /**
             * Returns the minimum SDK version on which this signer should be verified.
             */
            public int getMinSdkVersion() {
                return mMinSdkVersion;
            }

            /**
             * Returns the maximum SDK version on which this signer should be verified.
             */
            public int getMaxSdkVersion() {
                return mMaxSdkVersion;
            }

            /**
             * Returns whether rotation is targeting a development release.
             *
             * <p>A development release uses the SDK version of the previously released platform
             * until the SDK of the development release is finalized. To allow rotation to target a
             * development release after T, this attribute must be set to ensure rotation is used on
             * the development release but ignored on the released platform with the same API level.
             *
             * @deprecated This method only captures one use case for the signer targeting a
             *     development release attribute; use {@link #getSignerTargetsDevRelease()} instead.
             */
            public boolean getRotationTargetsDevRelease() {
                return mSignerTargetsDevRelease;
            }

            /**
             * Returns whether this signer is targeting a development release.
             *
             * <p>A development release uses the SDK version of the previously released platform
             * until the SDK of the development release is finalized. To allow a new signature
             * scheme version or algorithm to target a development release, this attribute must be
             * set to ensure the signer is used on the development release but is ignored on the
             * released platform with the same SDK version.
             *
             * <p>Note: This was previously referenced for rotation, but the attribute can apply to
             * any signer targeting a development release.
             */
            public boolean getSignerTargetsDevRelease() {
                return mSignerTargetsDevRelease;
            }

            /**
             * Returns the {@link SigningCertificateLineage} for this signer; when an APK has
             * SDK targeted signing configs, the lineage of each signer could potentially contain
             * a subset of the full signing lineage and / or different capabilities for each signer
             * in the lineage.
             */
            public SigningCertificateLineage getSigningCertificateLineage() {
                return mSigningCertificateLineage;
            }
        }

        /** Information about the APK Signature Scheme v3.2 hybrid signers. */
        public static class V32SchemeSignerInfo {
            private final V3SchemeSignerInfo mClassicalSignerInfo;
            private final V3SchemeSignerInfo mPqcSignerInfo;

            private V32SchemeSignerInfo(
                    V3SchemeSignerInfo classicalSignerInfo, V3SchemeSignerInfo pqcSignerInfo) {
                mClassicalSignerInfo = classicalSignerInfo;
                mPqcSignerInfo = pqcSignerInfo;
            }

            /**
             * Returns the {@link V3SchemeSignerInfo} of the signer that used a classical signature
             * algorithm to sign the v3.2 hybrid signature block.
             *
             * <p>In the case of errors during verification of this signer, it is possible that the
             * verifier will not have enough information to determine which is the classical signer.
             * If the algorithm type of neither signer can be determined due to an error parsing
             * the certificates, then the classical signer will typically be returned as the signer
             * without an error. If both signers resulted in errors, then the classical signer will
             * be returned as the first parsed signer in the hybrid block.
             */
            public V3SchemeSignerInfo getClassicalSignerInfo() {
                return mClassicalSignerInfo;
            }

            /**
             * Returns the {@link V3SchemeSignerInfo} of the signer that used a PQC signature
             * algorithm to sign the v3.2 hybrid signature block.
             *
             * <p>In the case of errors during verification of this signer, it is possible that the
             * verifier will not have enough information to determine which is the PQC signer.
             * If the algorithm type of neither signer can be determined due to an error parsing
             * the certificates, then the PQC signer will typically be returned as the signer
             * with an error. If both signers resulted in errors, then the PQC signer will be
             * returned as the second parsed signer in the hybrid block.
             */
            public V3SchemeSignerInfo getPqcSignerInfo() {
                return mPqcSignerInfo;
            }
        }

        /**
         * Information about an APK Signature Scheme V4 signer associated with the APK's
         * signature.
         */
        public static class V4SchemeSignerInfo {
            private final int mIndex;
            private final int mBlockId;
            private final int mMinSdkVersion;
            private final int mMaxSdkVersion;
            private final List<X509Certificate> mCerts;

            private final List<IssueWithParams> mErrors;
            private final List<IssueWithParams> mWarnings;
            private final List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest>
                    mContentDigests;

            private V4SchemeSignerInfo(ApkSigningBlockUtils.Result.SignerInfo result) {
                mIndex = result.index;
                mBlockId = result.blockId;
                mMinSdkVersion = result.minSdkVersion;
                mMaxSdkVersion = result.maxSdkVersion;
                mCerts = result.certs;
                mErrors = result.getErrors();
                mWarnings = result.getWarnings();
                mContentDigests = result.contentDigests;
            }

            /**
             * Returns this signer's {@code 0}-based index in the list of signers contained in the
             * APK's APK Signature Scheme v3 signature.
             */
            public int getIndex() {
                return mIndex;
            }

            /**
             * Returns the block ID associated with this V4 signer ({@code 0} for the legacy default
             * signer).
             */
            public int getBlockId() {
                return mBlockId;
            }

            /**
             * Returns the minimum SDK version targeted by this V4 signer entry, or {@code 0} for
             * legacy header signers.
             */
            public int getMinSdkVersion() {
                return mMinSdkVersion;
            }

            /**
             * Returns the maximum SDK version targeted by this V4 signer entry, or {@code 0} for
             * legacy header signers.
             */
            public int getMaxSdkVersion() {
                return mMaxSdkVersion;
            }

            /**
             * Returns this signer's signing certificate or {@code null} if not available. The
             * certificate is guaranteed to be available if no errors were encountered during
             * verification (see {@link #containsErrors()}.
             *
             * <p>This certificate contains the signer's public key.
             */
            public X509Certificate getCertificate() {
                return mCerts.isEmpty() ? null : mCerts.get(0);
            }

            /**
             * Returns this signer's certificates. The first certificate is for the signer's public
             * key. An empty list may be returned if an error was encountered during verification
             * (see {@link #containsErrors()}).
             */
            public List<X509Certificate> getCertificates() {
                return mCerts;
            }

            public boolean containsErrors() {
                return !mErrors.isEmpty();
            }

            public List<IssueWithParams> getErrors() {
                return mErrors;
            }

            public List<IssueWithParams> getWarnings() {
                return mWarnings;
            }

            public List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> getContentDigests() {
                return mContentDigests;
            }
        }

        /**
         * Information about an entry in the APK Signature Scheme v4.2 extension region.
         */
        public static class V42EntryInfo {
            private final int mBlockId;
            private final int mMinSdkVersion;
            private final int mMaxSdkVersion;
            private final int mEntryVersion;
            private final int mFlags;
            private final List<V4SchemeSignerInfo> mSigners;

            private V42EntryInfo(ApkSigningBlockUtils.Result.V42EntryInfo entry) {
                mBlockId = entry.blockId;
                mMinSdkVersion = entry.minSdkVersion;
                mMaxSdkVersion = entry.maxSdkVersion;
                mEntryVersion = entry.entryVersion;
                mFlags = entry.flags;
                List<V4SchemeSignerInfo> signers = new ArrayList<>(entry.signers.size());
                for (ApkSigningBlockUtils.Result.SignerInfo s : entry.signers) {
                    signers.add(new V4SchemeSignerInfo(s));
                }
                mSigners = Collections.unmodifiableList(signers);
            }

            /** Returns the APK Signing Block ID targeted by this entry. */
            public int getBlockId() {
                return mBlockId;
            }

            /** Returns the minimum SDK version targeted by this entry. */
            public int getMinSdkVersion() {
                return mMinSdkVersion;
            }

            /** Returns the maximum SDK version targeted by this entry. */
            public int getMaxSdkVersion() {
                return mMaxSdkVersion;
            }

            /** Returns the entry format version of this entry. */
            public int getEntryVersion() {
                return mEntryVersion;
            }

            /**
             * Returns the selection flags bitmask for this entry. Bit 0 ({@code 0x1}) indicates an
             * entry targeting a platform release under development; unrecognized bits are ignored.
             *
             * @return the raw 32-bit selection flags bitmask
             */
            public int getFlags() {
                return mFlags;
            }

            /**
             * Returns whether this entry targets a platform release under development (bit 0 of
             * {@link #getFlags()} is set).
             *
             * @return {@code true} if bit 0 ({@code 0x1}) is set, {@code false} otherwise
             */
            public boolean targetsDevRelease() {
                return (mFlags & V4ExtensionRegion.ENTRY_FLAG_TARGETS_DEV_RELEASE) != 0;
            }

            /**
             * Returns the verified V4 signer records in this entry, or an empty list if the entry
             * used an unsupported {@code entry_version} and was skipped.
             */
            public List<V4SchemeSignerInfo> getSigners() {
                return mSigners;
            }
        }

        /**
         * Information about SourceStamp associated with the APK's signature.
         */
        public static class SourceStampInfo {
            public enum SourceStampVerificationStatus {
                /** The stamp is present and was successfully verified. */
                STAMP_VERIFIED,
                /** The stamp is present but failed verification. */
                STAMP_VERIFICATION_FAILED,
                /** The expected cert digest did not match the digest in the APK. */
                CERT_DIGEST_MISMATCH,
                /** The stamp is not present at all. */
                STAMP_MISSING,
                /** The stamp is at least partially present, but was not able to be verified. */
                STAMP_NOT_VERIFIED,
                /** The stamp was not able to be verified due to an unexpected error. */
                VERIFICATION_ERROR
            }

            private final List<X509Certificate> mCertificates;
            private final List<X509Certificate> mCertificateLineage;

            private final List<IssueWithParams> mErrors;
            private final List<IssueWithParams> mWarnings;
            private final List<IssueWithParams> mInfoMessages;

            private final SourceStampVerificationStatus mSourceStampVerificationStatus;

            private final long mTimestamp;

            private SourceStampInfo(ApkSignerInfo result) {
                mCertificates = result.certs;
                mCertificateLineage = result.certificateLineage;
                mErrors = ApkVerificationIssueAdapter.getIssuesFromVerificationIssues(
                        result.getErrors());
                mWarnings = ApkVerificationIssueAdapter.getIssuesFromVerificationIssues(
                        result.getWarnings());
                mInfoMessages = ApkVerificationIssueAdapter.getIssuesFromVerificationIssues(
                        result.getInfoMessages());
                if (mErrors.isEmpty() && mWarnings.isEmpty()) {
                    mSourceStampVerificationStatus = SourceStampVerificationStatus.STAMP_VERIFIED;
                } else {
                    mSourceStampVerificationStatus =
                            SourceStampVerificationStatus.STAMP_VERIFICATION_FAILED;
                }
                mTimestamp = result.timestamp;
            }

            SourceStampInfo(SourceStampVerificationStatus sourceStampVerificationStatus) {
                mCertificates = Collections.emptyList();
                mCertificateLineage = Collections.emptyList();
                mErrors = Collections.emptyList();
                mWarnings = Collections.emptyList();
                mInfoMessages = Collections.emptyList();
                mSourceStampVerificationStatus = sourceStampVerificationStatus;
                mTimestamp = 0;
            }

            /**
             * Returns the SourceStamp's signing certificate or {@code null} if not available. The
             * certificate is guaranteed to be available if no errors were encountered during
             * verification (see {@link #containsErrors()}.
             *
             * <p>This certificate contains the SourceStamp's public key.
             */
            public X509Certificate getCertificate() {
                return mCertificates.isEmpty() ? null : mCertificates.get(0);
            }

            /**
             * Returns a list containing all of the certificates in the stamp certificate lineage.
             */
            public List<X509Certificate> getCertificatesInLineage() {
                return mCertificateLineage;
            }

            public boolean containsErrors() {
                return !mErrors.isEmpty();
            }

            /**
             * Returns {@code true} if any info messages were encountered during verification of
             * this source stamp.
             */
            public boolean containsInfoMessages() {
                return !mInfoMessages.isEmpty();
            }

            public List<IssueWithParams> getErrors() {
                return mErrors;
            }

            public List<IssueWithParams> getWarnings() {
                return mWarnings;
            }

            /**
             * Returns a {@code List} of {@link IssueWithParams} representing info messages
             * that were encountered during verification of the source stamp.
             */
            public List<IssueWithParams> getInfoMessages() {
                return mInfoMessages;
            }

            /**
             * Returns the reason for any source stamp verification failures, or {@code
             * STAMP_VERIFIED} if the source stamp was successfully verified.
             */
            public SourceStampVerificationStatus getSourceStampVerificationStatus() {
                return mSourceStampVerificationStatus;
            }

            /**
             * Returns the epoch timestamp in seconds representing the time this source stamp block
             * was signed, or 0 if the timestamp is not available.
             */
            public long getTimestampEpochSeconds() {
                return mTimestamp;
            }
        }
    }

    /**
     * Error or warning encountered while verifying an APK's signatures.
     */
    public enum Issue {

        /**
         * APK is not JAR-signed.
         */
        JAR_SIG_NO_SIGNATURES("No JAR signatures"),

        /**
         * APK signature scheme v1 has exceeded the maximum number of jar signers.
         * <ul>
         * <li>Parameter 1: maximum allowed signers ({@code Integer})</li>
         * <li>Parameter 2: total number of signers ({@code Integer})</li>
         * </ul>
         */
        JAR_SIG_MAX_SIGNATURES_EXCEEDED(
                "APK Signature Scheme v1 only supports a maximum of %1$d signers, found %2$d"),

        /**
         * APK does not contain any entries covered by JAR signatures.
         */
        JAR_SIG_NO_SIGNED_ZIP_ENTRIES("No JAR entries covered by JAR signatures"),

        /**
         * APK contains multiple entries with the same name.
         *
         * <ul>
         * <li>Parameter 1: name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_DUPLICATE_ZIP_ENTRY("Duplicate entry: %1$s"),

        /**
         * JAR manifest contains a section with a duplicate name.
         *
         * <ul>
         * <li>Parameter 1: section name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_DUPLICATE_MANIFEST_SECTION("Duplicate section in META-INF/MANIFEST.MF: %1$s"),

        /**
         * JAR manifest contains a section without a name.
         *
         * <ul>
         * <li>Parameter 1: section index (1-based) ({@code Integer})</li>
         * </ul>
         */
        JAR_SIG_UNNNAMED_MANIFEST_SECTION(
                "Malformed META-INF/MANIFEST.MF: invidual section #%1$d does not have a name"),

        /**
         * JAR signature file contains a section without a name.
         *
         * <ul>
         * <li>Parameter 1: signature file name ({@code String})</li>
         * <li>Parameter 2: section index (1-based) ({@code Integer})</li>
         * </ul>
         */
        JAR_SIG_UNNNAMED_SIG_FILE_SECTION(
                "Malformed %1$s: invidual section #%2$d does not have a name"),

        /** APK is missing the JAR manifest entry (META-INF/MANIFEST.MF). */
        JAR_SIG_NO_MANIFEST("Missing META-INF/MANIFEST.MF"),

        /**
         * JAR manifest references an entry which is not there in the APK.
         *
         * <ul>
         * <li>Parameter 1: entry name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_MISSING_ZIP_ENTRY_REFERENCED_IN_MANIFEST(
                "%1$s entry referenced by META-INF/MANIFEST.MF not found in the APK"),

        /**
         * JAR manifest does not list a digest for the specified entry.
         *
         * <ul>
         * <li>Parameter 1: entry name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_NO_ZIP_ENTRY_DIGEST_IN_MANIFEST("No digest for %1$s in META-INF/MANIFEST.MF"),

        /**
         * JAR signature does not list a digest for the specified entry.
         *
         * <ul>
         * <li>Parameter 1: entry name ({@code String})</li>
         * <li>Parameter 2: signature file name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_NO_ZIP_ENTRY_DIGEST_IN_SIG_FILE("No digest for %1$s in %2$s"),

        /**
         * The specified JAR entry is not covered by JAR signature.
         *
         * <ul>
         * <li>Parameter 1: entry name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_ZIP_ENTRY_NOT_SIGNED("%1$s entry not signed"),

        /**
         * JAR signature uses different set of signers to protect the two specified ZIP entries.
         *
         * <ul>
         * <li>Parameter 1: first entry name ({@code String})</li>
         * <li>Parameter 2: first entry signer names ({@code List<String>})</li>
         * <li>Parameter 3: second entry name ({@code String})</li>
         * <li>Parameter 4: second entry signer names ({@code List<String>})</li>
         * </ul>
         */
        JAR_SIG_ZIP_ENTRY_SIGNERS_MISMATCH(
                "Entries %1$s and %3$s are signed with different sets of signers"
                        + " : <%2$s> vs <%4$s>"),

        /**
         * Digest of the specified ZIP entry's data does not match the digest expected by the JAR
         * signature.
         *
         * <ul>
         * <li>Parameter 1: entry name ({@code String})</li>
         * <li>Parameter 2: digest algorithm (e.g., SHA-256) ({@code String})</li>
         * <li>Parameter 3: name of the entry in which the expected digest is specified
         *     ({@code String})</li>
         * <li>Parameter 4: base64-encoded actual digest ({@code String})</li>
         * <li>Parameter 5: base64-encoded expected digest ({@code String})</li>
         * </ul>
         */
        JAR_SIG_ZIP_ENTRY_DIGEST_DID_NOT_VERIFY(
                "%2$s digest of %1$s does not match the digest specified in %3$s"
                        + ". Expected: <%5$s>, actual: <%4$s>"),

        /**
         * Digest of the JAR manifest main section did not verify.
         *
         * <ul>
         * <li>Parameter 1: digest algorithm (e.g., SHA-256) ({@code String})</li>
         * <li>Parameter 2: name of the entry in which the expected digest is specified
         *     ({@code String})</li>
         * <li>Parameter 3: base64-encoded actual digest ({@code String})</li>
         * <li>Parameter 4: base64-encoded expected digest ({@code String})</li>
         * </ul>
         */
        JAR_SIG_MANIFEST_MAIN_SECTION_DIGEST_DID_NOT_VERIFY(
                "%1$s digest of META-INF/MANIFEST.MF main section does not match the digest"
                        + " specified in %2$s. Expected: <%4$s>, actual: <%3$s>"),

        /**
         * Digest of the specified JAR manifest section does not match the digest expected by the
         * JAR signature.
         *
         * <ul>
         * <li>Parameter 1: section name ({@code String})</li>
         * <li>Parameter 2: digest algorithm (e.g., SHA-256) ({@code String})</li>
         * <li>Parameter 3: name of the signature file in which the expected digest is specified
         *     ({@code String})</li>
         * <li>Parameter 4: base64-encoded actual digest ({@code String})</li>
         * <li>Parameter 5: base64-encoded expected digest ({@code String})</li>
         * </ul>
         */
        JAR_SIG_MANIFEST_SECTION_DIGEST_DID_NOT_VERIFY(
                "%2$s digest of META-INF/MANIFEST.MF section for %1$s does not match the digest"
                        + " specified in %3$s. Expected: <%5$s>, actual: <%4$s>"),

        /**
         * JAR signature file does not contain the whole-file digest of the JAR manifest file. The
         * digest speeds up verification of JAR signature.
         *
         * <ul>
         * <li>Parameter 1: name of the signature file ({@code String})</li>
         * </ul>
         */
        JAR_SIG_NO_MANIFEST_DIGEST_IN_SIG_FILE(
                "%1$s does not specify digest of META-INF/MANIFEST.MF"
                        + ". This slows down verification."),

        /**
         * APK is signed using APK Signature Scheme v2 or newer, but JAR signature file does not
         * contain protections against stripping of these newer scheme signatures.
         *
         * <ul>
         * <li>Parameter 1: name of the signature file ({@code String})</li>
         * </ul>
         */
        JAR_SIG_NO_APK_SIG_STRIP_PROTECTION(
                "APK is signed using APK Signature Scheme v2 but these signatures may be stripped"
                        + " without being detected because %1$s does not contain anti-stripping"
                        + " protections."),

        /**
         * JAR signature of the signer is missing a file/entry.
         *
         * <ul>
         * <li>Parameter 1: name of the encountered file ({@code String})</li>
         * <li>Parameter 2: name of the missing file ({@code String})</li>
         * </ul>
         */
        JAR_SIG_MISSING_FILE("Partial JAR signature. Found: %1$s, missing: %2$s"),

        /**
         * An exception was encountered while verifying JAR signature contained in a signature block
         * against the signature file.
         *
         * <ul>
         * <li>Parameter 1: name of the signature block file ({@code String})</li>
         * <li>Parameter 2: name of the signature file ({@code String})</li>
         * <li>Parameter 3: exception ({@code Throwable})</li>
         * </ul>
         */
        JAR_SIG_VERIFY_EXCEPTION("Failed to verify JAR signature %1$s against %2$s: %3$s"),

        /**
         * JAR signature contains unsupported digest algorithm.
         *
         * <ul>
         * <li>Parameter 1: name of the signature block file ({@code String})</li>
         * <li>Parameter 2: digest algorithm OID ({@code String})</li>
         * <li>Parameter 3: signature algorithm OID ({@code String})</li>
         * <li>Parameter 4: API Levels on which this combination of algorithms is not supported
         *     ({@code String})</li>
         * <li>Parameter 5: user-friendly variant of digest algorithm ({@code String})</li>
         * <li>Parameter 6: user-friendly variant of signature algorithm ({@code String})</li>
         * </ul>
         */
        JAR_SIG_UNSUPPORTED_SIG_ALG(
                "JAR signature %1$s uses digest algorithm %5$s and signature algorithm %6$s which"
                        + " is not supported on API Level(s) %4$s for which this APK is being"
                        + " verified"),

        /**
         * An exception was encountered while parsing JAR signature contained in a signature block.
         *
         * <ul>
         * <li>Parameter 1: name of the signature block file ({@code String})</li>
         * <li>Parameter 2: exception ({@code Throwable})</li>
         * </ul>
         */
        JAR_SIG_PARSE_EXCEPTION("Failed to parse JAR signature %1$s: %2$s"),

        /**
         * An exception was encountered while parsing a certificate contained in the JAR signature
         * block.
         *
         * <ul>
         * <li>Parameter 1: name of the signature block file ({@code String})</li>
         * <li>Parameter 2: exception ({@code Throwable})</li>
         * </ul>
         */
        JAR_SIG_MALFORMED_CERTIFICATE("Malformed certificate in JAR signature %1$s: %2$s"),

        /**
         * JAR signature contained in a signature block file did not verify against the signature
         * file.
         *
         * <ul>
         * <li>Parameter 1: name of the signature block file ({@code String})</li>
         * <li>Parameter 2: name of the signature file ({@code String})</li>
         * </ul>
         */
        JAR_SIG_DID_NOT_VERIFY("JAR signature %1$s did not verify against %2$s"),

        /**
         * JAR signature contains no verified signers.
         *
         * <ul>
         * <li>Parameter 1: name of the signature block file ({@code String})</li>
         * </ul>
         */
        JAR_SIG_NO_SIGNERS("JAR signature %1$s contains no signers"),

        /**
         * JAR signature file contains a section with a duplicate name.
         *
         * <ul>
         * <li>Parameter 1: signature file name ({@code String})</li>
         * <li>Parameter 1: section name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_DUPLICATE_SIG_FILE_SECTION("Duplicate section in %1$s: %2$s"),

        /**
         * JAR signature file's main section doesn't contain the mandatory Signature-Version
         * attribute.
         *
         * <ul>
         * <li>Parameter 1: signature file name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_MISSING_VERSION_ATTR_IN_SIG_FILE(
                "Malformed %1$s: missing Signature-Version attribute"),

        /**
         * JAR signature file references an unknown APK signature scheme ID.
         *
         * <ul>
         * <li>Parameter 1: name of the signature file ({@code String})</li>
         * <li>Parameter 2: unknown APK signature scheme ID ({@code} Integer)</li>
         * </ul>
         */
        JAR_SIG_UNKNOWN_APK_SIG_SCHEME_ID(
                "JAR signature %1$s references unknown APK signature scheme ID: %2$d"),

        /**
         * JAR signature file indicates that the APK is supposed to be signed with a supported APK
         * signature scheme (in addition to the JAR signature) but no such signature was found in
         * the APK.
         *
         * <ul>
         * <li>Parameter 1: name of the signature file ({@code String})</li>
         * <li>Parameter 2: APK signature scheme ID ({@code} Integer)</li>
         * <li>Parameter 3: APK signature scheme English name ({@code} String)</li>
         * </ul>
         */
        JAR_SIG_MISSING_APK_SIG_REFERENCED(
                "JAR signature %1$s indicates the APK is signed using %3$s but no such signature"
                        + " was found. Signature stripped?"),

        /**
         * JAR entry is not covered by signature and thus unauthorized modifications to its contents
         * will not be detected.
         *
         * <ul>
         * <li>Parameter 1: entry name ({@code String})</li>
         * </ul>
         */
        JAR_SIG_UNPROTECTED_ZIP_ENTRY(
                "%1$s not protected by signature. Unauthorized modifications to this JAR entry"
                        + " will not be detected. Delete or move the entry outside of META-INF/."),

        /**
         * APK which is both JAR-signed and signed using APK Signature Scheme v2 contains an APK
         * Signature Scheme v2 signature from this signer, but does not contain a JAR signature
         * from this signer.
         */
        JAR_SIG_MISSING("No JAR signature from this signer"),

        /**
         * APK is targeting a sandbox version which requires APK Signature Scheme v2 signature but
         * no such signature was found.
         *
         * <ul>
         * <li>Parameter 1: target sandbox version ({@code Integer})</li>
         * </ul>
         */
        NO_SIG_FOR_TARGET_SANDBOX_VERSION(
                "Missing APK Signature Scheme v2 signature required for target sandbox version"
                        + " %1$d"),

        /**
         * APK is targeting an SDK version that requires a minimum signature scheme version, but the
         * APK is not signed with that version or later.
         *
         * <ul>
         *     <li>Parameter 1: target SDK Version (@code Integer})</li>
         *     <li>Parameter 2: minimum signature scheme version ((@code Integer})</li>
         * </ul>
         */
        MIN_SIG_SCHEME_FOR_TARGET_SDK_NOT_MET(
                "Target SDK version %1$d requires a minimum of signature scheme v%2$d; the APK is"
                        + " not signed with this or a later signature scheme"),

        /**
         * APK which is both JAR-signed and signed using APK Signature Scheme v2 contains a JAR
         * signature from this signer, but does not contain an APK Signature Scheme v2 signature
         * from this signer.
         */
        V2_SIG_MISSING("No APK Signature Scheme v2 signature from this signer"),

        /**
         * Failed to parse the list of signers contained in the APK Signature Scheme v2 signature.
         */
        V2_SIG_MALFORMED_SIGNERS("Malformed list of signers"),

        /**
         * Failed to parse this signer's signer block contained in the APK Signature Scheme v2
         * signature.
         */
        V2_SIG_MALFORMED_SIGNER("Malformed signer block"),

        /**
         * Public key embedded in the APK Signature Scheme v2 signature of this signer could not be
         * parsed.
         *
         * <ul>
         * <li>Parameter 1: error details ({@code Throwable})</li>
         * </ul>
         */
        V2_SIG_MALFORMED_PUBLIC_KEY("Malformed public key: %1$s"),

        /**
         * This APK Signature Scheme v2 signer's certificate could not be parsed.
         *
         * <ul>
         * <li>Parameter 1: index ({@code 0}-based) of the certificate in the signer's list of
         *     certificates ({@code Integer})</li>
         * <li>Parameter 2: sequence number ({@code 1}-based) of the certificate in the signer's
         *     list of certificates ({@code Integer})</li>
         * <li>Parameter 3: error details ({@code Throwable})</li>
         * </ul>
         */
        V2_SIG_MALFORMED_CERTIFICATE("Malformed certificate #%2$d: %3$s"),

        /**
         * Failed to parse this signer's signature record contained in the APK Signature Scheme v2
         * signature.
         *
         * <ul>
         * <li>Parameter 1: record number (first record is {@code 1}) ({@code Integer})</li>
         * </ul>
         */
        V2_SIG_MALFORMED_SIGNATURE("Malformed APK Signature Scheme v2 signature record #%1$d"),

        /**
         * Failed to parse this signer's digest record contained in the APK Signature Scheme v2
         * signature.
         *
         * <ul>
         * <li>Parameter 1: record number (first record is {@code 1}) ({@code Integer})</li>
         * </ul>
         */
        V2_SIG_MALFORMED_DIGEST("Malformed APK Signature Scheme v2 digest record #%1$d"),

        /**
         * This APK Signature Scheme v2 signer contains a malformed additional attribute.
         *
         * <ul>
         * <li>Parameter 1: attribute number (first attribute is {@code 1}) {@code Integer})</li>
         * </ul>
         */
        V2_SIG_MALFORMED_ADDITIONAL_ATTRIBUTE("Malformed additional attribute #%1$d"),

        /**
         * APK Signature Scheme v2 signature references an unknown APK signature scheme ID.
         *
         * <ul>
         * <li>Parameter 1: signer index ({@code Integer})</li>
         * <li>Parameter 2: unknown APK signature scheme ID ({@code} Integer)</li>
         * </ul>
         */
        V2_SIG_UNKNOWN_APK_SIG_SCHEME_ID(
                "APK Signature Scheme v2 signer: %1$s references unknown APK signature scheme ID: "
                        + "%2$d"),

        /**
         * APK Signature Scheme v2 signature indicates that the APK is supposed to be signed with a
         * supported APK signature scheme (in addition to the v2 signature) but no such signature
         * was found in the APK.
         *
         * <ul>
         * <li>Parameter 1: signer index ({@code Integer})</li>
         * <li>Parameter 2: APK signature scheme English name ({@code} String)</li>
         * </ul>
         */
        V2_SIG_MISSING_APK_SIG_REFERENCED(
                "APK Signature Scheme v2 signature %1$s indicates the APK is signed using %2$s but "
                        + "no such signature was found. Signature stripped?"),

        /**
         * APK signature scheme v2 has exceeded the maximum number of signers.
         * <ul>
         * <li>Parameter 1: maximum allowed signers ({@code Integer})</li>
         * <li>Parameter 2: total number of signers ({@code Integer})</li>
         * </ul>
         */
        V2_SIG_MAX_SIGNATURES_EXCEEDED(
                "APK Signature Scheme V2 only supports a maximum of %1$d signers, found %2$d"),

        /**
         * APK Signature Scheme v2 signature contains no signers.
         */
        V2_SIG_NO_SIGNERS("No signers in APK Signature Scheme v2 signature"),

        /**
         * This APK Signature Scheme v2 signer contains a signature produced using an unknown
         * algorithm.
         *
         * <ul>
         * <li>Parameter 1: algorithm ID ({@code Integer})</li>
         * </ul>
         */
        V2_SIG_UNKNOWN_SIG_ALGORITHM("Unknown signature algorithm: %1$#x"),

        /**
         * This APK Signature Scheme v2 signer contains an unknown additional attribute.
         *
         * <ul>
         * <li>Parameter 1: attribute ID ({@code Integer})</li>
         * </ul>
         */
        V2_SIG_UNKNOWN_ADDITIONAL_ATTRIBUTE("Unknown additional attribute: ID %1$#x"),

        /**
         * An exception was encountered while verifying APK Signature Scheme v2 signature of this
         * signer.
         *
         * <ul>
         * <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})</li>
         * <li>Parameter 2: exception ({@code Throwable})</li>
         * </ul>
         */
        V2_SIG_VERIFY_EXCEPTION("Failed to verify %1$s signature: %2$s"),

        /**
         * APK Signature Scheme v2 signature over this signer's signed-data block did not verify.
         *
         * <ul>
         * <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})</li>
         * </ul>
         */
        V2_SIG_DID_NOT_VERIFY("%1$s signature over signed-data did not verify"),

        /**
         * This APK Signature Scheme v2 signer offers no signatures.
         */
        V2_SIG_NO_SIGNATURES("No signatures"),

        /**
         * This APK Signature Scheme v2 signer offers signatures but none of them are supported.
         */
        V2_SIG_NO_SUPPORTED_SIGNATURES("No supported signatures: %1$s"),

        /**
         * This APK Signature Scheme v2 signer offers no certificates.
         */
        V2_SIG_NO_CERTIFICATES("No certificates"),

        /**
         * This APK Signature Scheme v2 signer's public key listed in the signer's certificate does
         * not match the public key listed in the signatures record.
         *
         * <ul>
         * <li>Parameter 1: hex-encoded public key from certificate ({@code String})</li>
         * <li>Parameter 2: hex-encoded public key from signatures record ({@code String})</li>
         * </ul>
         */
        V2_SIG_PUBLIC_KEY_MISMATCH_BETWEEN_CERTIFICATE_AND_SIGNATURES_RECORD(
                "Public key mismatch between certificate and signature record: <%1$s> vs <%2$s>"),

        /**
         * This APK Signature Scheme v2 signer's signature algorithms listed in the signatures
         * record do not match the signature algorithms listed in the signatures record.
         *
         * <ul>
         * <li>Parameter 1: signature algorithms from signatures record ({@code List<Integer>})</li>
         * <li>Parameter 2: signature algorithms from digests record ({@code List<Integer>})</li>
         * </ul>
         */
        V2_SIG_SIG_ALG_MISMATCH_BETWEEN_SIGNATURES_AND_DIGESTS_RECORDS(
                "Signature algorithms mismatch between signatures and digests records"
                        + ": %1$s vs %2$s"),

        /**
         * The APK's digest does not match the digest contained in the APK Signature Scheme v2
         * signature.
         *
         * <ul>
         * <li>Parameter 1: content digest algorithm ({@link ContentDigestAlgorithm})</li>
         * <li>Parameter 2: hex-encoded expected digest of the APK ({@code String})</li>
         * <li>Parameter 3: hex-encoded actual digest of the APK ({@code String})</li>
         * </ul>
         */
        V2_SIG_APK_DIGEST_DID_NOT_VERIFY(
                "APK integrity check failed. %1$s digest mismatch."
                        + " Expected: <%2$s>, actual: <%3$s>"),

        /**
         * The APK contains a v2 signature scheme block with a PQC signer. Single PQC signers are
         * not supported by all versions of the platform to which the signer could apply.
         *
         * <ul>
         *   <li>Parameter 1: Key algorithm of the PQC signer ({@code String})
         * </ul>
         */
        V2_SIG_UNSUPPORTED_PQC_ALGORITHM(
                "The v2 signature scheme block contains an unsupported post-quantum (PQC) signer"
                        + " (%1$s)"),

        /**
         * Failed to parse the list of signers contained in the APK Signature Scheme v3 signature.
         */
        V3_SIG_MALFORMED_SIGNERS("Malformed list of signers"),

        /**
         * Failed to parse this signer's signer block contained in the APK Signature Scheme v3
         * signature.
         */
        V3_SIG_MALFORMED_SIGNER("Malformed signer block"),

        /**
         * Public key embedded in the APK Signature Scheme v3 signature of this signer could not be
         * parsed.
         *
         * <ul>
         * <li>Parameter 1: error details ({@code Throwable})</li>
         * </ul>
         */
        V3_SIG_MALFORMED_PUBLIC_KEY("Malformed public key: %1$s"),

        /**
         * This APK Signature Scheme v3 signer's certificate could not be parsed.
         *
         * <ul>
         * <li>Parameter 1: index ({@code 0}-based) of the certificate in the signer's list of
         *     certificates ({@code Integer})</li>
         * <li>Parameter 2: sequence number ({@code 1}-based) of the certificate in the signer's
         *     list of certificates ({@code Integer})</li>
         * <li>Parameter 3: error details ({@code Throwable})</li>
         * </ul>
         */
        V3_SIG_MALFORMED_CERTIFICATE("Malformed certificate #%2$d: %3$s"),

        /**
         * Failed to parse this signer's signature record contained in the APK Signature Scheme v3
         * signature.
         *
         * <ul>
         * <li>Parameter 1: record number (first record is {@code 1}) ({@code Integer})</li>
         * </ul>
         */
        V3_SIG_MALFORMED_SIGNATURE("Malformed APK Signature Scheme v3 signature record #%1$d"),

        /**
         * Failed to parse this signer's digest record contained in the APK Signature Scheme v3
         * signature.
         *
         * <ul>
         * <li>Parameter 1: record number (first record is {@code 1}) ({@code Integer})</li>
         * </ul>
         */
        V3_SIG_MALFORMED_DIGEST("Malformed APK Signature Scheme v3 digest record #%1$d"),

        /**
         * This APK Signature Scheme v3 signer contains a malformed additional attribute.
         *
         * <ul>
         * <li>Parameter 1: attribute number (first attribute is {@code 1}) {@code Integer})</li>
         * </ul>
         */
        V3_SIG_MALFORMED_ADDITIONAL_ATTRIBUTE("Malformed additional attribute #%1$d"),

        /**
         * APK Signature Scheme v3 signature contains no signers.
         */
        V3_SIG_NO_SIGNERS("No signers in APK Signature Scheme v3 signature"),

        /**
         * APK Signature Scheme v3 signature contains multiple signers (only one allowed per
         * platform version).
         */
        V3_SIG_MULTIPLE_SIGNERS("Multiple APK Signature Scheme v3 signatures found for a single "
                + " platform version."),

        /**
         * APK Signature Scheme v3 signature found, but multiple v1 and/or multiple v2 signers
         * found, where only one may be used with APK Signature Scheme v3
         */
        V3_SIG_MULTIPLE_PAST_SIGNERS("Multiple signatures found for pre-v3 signing with an APK "
                + " Signature Scheme v3 signer.  Only one allowed."),

        /**
         * APK Signature Scheme v3 signature found, but its signer doesn't match the v1/v2 signers,
         * or have them as the root of its signing certificate history
         */
        V3_SIG_PAST_SIGNERS_MISMATCH(
                "v3 signer differs from v1/v2 signer without proper signing certificate lineage."),

        /**
         * This APK Signature Scheme v3 signer contains a signature produced using an unknown
         * algorithm.
         *
         * <ul>
         * <li>Parameter 1: algorithm ID ({@code Integer})</li>
         * </ul>
         */
        V3_SIG_UNKNOWN_SIG_ALGORITHM("Unknown signature algorithm: %1$#x"),

        /**
         * This APK Signature Scheme v3 signer contains an unknown additional attribute.
         *
         * <ul>
         * <li>Parameter 1: attribute ID ({@code Integer})</li>
         * </ul>
         */
        V3_SIG_UNKNOWN_ADDITIONAL_ATTRIBUTE("Unknown additional attribute: ID %1$#x"),

        /**
         * An exception was encountered while verifying APK Signature Scheme v3 signature of this
         * signer.
         *
         * <ul>
         * <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})</li>
         * <li>Parameter 2: exception ({@code Throwable})</li>
         * </ul>
         */
        V3_SIG_VERIFY_EXCEPTION("Failed to verify %1$s signature: %2$s"),

        /**
         * The APK Signature Scheme v3 signer contained an invalid value for either min or max SDK
         * versions.
         *
         * <ul>
         * <li>Parameter 1: minSdkVersion ({@code Integer})
         * <li>Parameter 2: maxSdkVersion ({@code Integer})
         * </ul>
         */
        V3_SIG_INVALID_SDK_VERSIONS("Invalid SDK Version parameter(s) encountered in APK Signature "
                + "scheme v3 signature: minSdkVersion %1$s maxSdkVersion: %2$s"),

        /**
         * APK Signature Scheme v3 signature over this signer's signed-data block did not verify.
         *
         * <ul>
         * <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})</li>
         * </ul>
         */
        V3_SIG_DID_NOT_VERIFY("%1$s signature over signed-data did not verify"),

        /**
         * This APK Signature Scheme v3 signer offers no signatures.
         */
        V3_SIG_NO_SIGNATURES("No signatures"),

        /**
         * This APK Signature Scheme v3 signer offers signatures but none of them are supported.
         */
        V3_SIG_NO_SUPPORTED_SIGNATURES("No supported signatures"),

        /**
         * This APK Signature Scheme v3 signer offers no certificates.
         */
        V3_SIG_NO_CERTIFICATES("No certificates"),

        /**
         * This APK Signature Scheme v3 signer's minSdkVersion listed in the signer's signed data
         * does not match the minSdkVersion listed in the signatures record.
         *
         * <ul>
         * <li>Parameter 1: minSdkVersion in signature record ({@code Integer}) </li>
         * <li>Parameter 2: minSdkVersion in signed data ({@code Integer}) </li>
         * </ul>
         */
        V3_MIN_SDK_VERSION_MISMATCH_BETWEEN_SIGNER_AND_SIGNED_DATA_RECORD(
                "minSdkVersion mismatch between signed data and signature record:"
                        + " <%1$s> vs <%2$s>"),

        /**
         * This APK Signature Scheme v3 signer's maxSdkVersion listed in the signer's signed data
         * does not match the maxSdkVersion listed in the signatures record.
         *
         * <ul>
         * <li>Parameter 1: maxSdkVersion in signature record ({@code Integer}) </li>
         * <li>Parameter 2: maxSdkVersion in signed data ({@code Integer}) </li>
         * </ul>
         */
        V3_MAX_SDK_VERSION_MISMATCH_BETWEEN_SIGNER_AND_SIGNED_DATA_RECORD(
                "maxSdkVersion mismatch between signed data and signature record:"
                        + " <%1$s> vs <%2$s>"),

        /**
         * This APK Signature Scheme v3 signer's public key listed in the signer's certificate does
         * not match the public key listed in the signatures record.
         *
         * <ul>
         * <li>Parameter 1: hex-encoded public key from certificate ({@code String})</li>
         * <li>Parameter 2: hex-encoded public key from signatures record ({@code String})</li>
         * </ul>
         */
        V3_SIG_PUBLIC_KEY_MISMATCH_BETWEEN_CERTIFICATE_AND_SIGNATURES_RECORD(
                "Public key mismatch between certificate and signature record: <%1$s> vs <%2$s>"),

        /**
         * This APK Signature Scheme v3 signer's signature algorithms listed in the signatures
         * record do not match the signature algorithms listed in the signatures record.
         *
         * <ul>
         * <li>Parameter 1: signature algorithms from signatures record ({@code List<Integer>})</li>
         * <li>Parameter 2: signature algorithms from digests record ({@code List<Integer>})</li>
         * </ul>
         */
        V3_SIG_SIG_ALG_MISMATCH_BETWEEN_SIGNATURES_AND_DIGESTS_RECORDS(
                "Signature algorithms mismatch between signatures and digests records"
                        + ": %1$s vs %2$s"),

        /**
         * The APK's digest does not match the digest contained in the APK Signature Scheme v3
         * signature.
         *
         * <ul>
         * <li>Parameter 1: content digest algorithm ({@link ContentDigestAlgorithm})</li>
         * <li>Parameter 2: hex-encoded expected digest of the APK ({@code String})</li>
         * <li>Parameter 3: hex-encoded actual digest of the APK ({@code String})</li>
         * </ul>
         */
        V3_SIG_APK_DIGEST_DID_NOT_VERIFY(
                "APK integrity check failed. %1$s digest mismatch."
                        + " Expected: <%2$s>, actual: <%3$s>"),

        /**
         * The signer's SigningCertificateLineage attribute containd a proof-of-rotation record with
         * signature(s) that did not verify.
         */
        V3_SIG_POR_DID_NOT_VERIFY("SigningCertificateLineage attribute containd a proof-of-rotation"
                + " record with signature(s) that did not verify."),

        /**
         * Failed to parse the SigningCertificateLineage structure in the APK Signature Scheme v3
         * signature's additional attributes section.
         */
        V3_SIG_MALFORMED_LINEAGE("Failed to parse the SigningCertificateLineage structure in the "
                + "APK Signature Scheme v3 signature's additional attributes section."),

        /**
         * The APK's signing certificate does not match the terminal node in the provided
         * proof-of-rotation structure describing the signing certificate history
         */
        V3_SIG_POR_CERT_MISMATCH(
                "APK signing certificate differs from the associated certificate found in the "
                        + "signer's SigningCertificateLineage."),

        /**
         * The APK Signature Scheme v3 signers encountered do not offer a continuous set of
         * supported platform versions.  Either they overlap, resulting in potentially two
         * acceptable signers for a platform version, or there are holes which would create problems
         * in the event of platform version upgrades.
         */
        V3_INCONSISTENT_SDK_VERSIONS("APK Signature Scheme v3 signers supported min/max SDK "
                + "versions are not continuous."),

        /**
         * The APK Signature Scheme v3 signers don't cover all requested SDK versions.
         *
         *  <ul>
         * <li>Parameter 1: minSdkVersion ({@code Integer})
         * <li>Parameter 2: maxSdkVersion ({@code Integer})
         * </ul>
         */
        V3_MISSING_SDK_VERSIONS("APK Signature Scheme v3 signers supported min/max SDK "
                + "versions do not cover the entire desired range.  Found min:  %1$s max %2$s"),

        /**
         * The SigningCertificateLineages for different platform versions using APK Signature Scheme
         * v3 do not go together.  Specifically, each should be a subset of another, with the size
         * of each increasing as the platform level increases.
         */
        V3_INCONSISTENT_LINEAGES("SigningCertificateLineages targeting different platform versions"
                + " using APK Signature Scheme v3 are not all a part of the same overall lineage."),

        /**
         * The APK contains a v3.0 or v3.1 signing block with a post-quantum (PQC) signer.
         * Standalone PQC signers are not supported by all versions of the platform to which the
         * signer could apply
         *
         * <ul>
         *   <li>Parameter 1: Version of signing block with PQC signer ({@code String})
         *   <li>Parameter 2: Key algorithm of the PQC signer ({@code String})
         * </ul>
         */
        V3_PQC_SIGNER_NOT_SUPPORTED(
                "The v%1$s signature scheme block contains a post-quantum (PQC) signer (%2$s); "
                        + "PQC signers are only supported in the v3.2 hybrid block"),

        /**
         * The v3 stripping protection attribute for rotation is present, but a v3.1 signing block
         * was not found.
         *
         * <ul>
         * <li>Parameter 1: min SDK version supporting rotation from attribute ({@code Integer})
         * </ul>
         */
        V31_BLOCK_MISSING(
                "The v3 signer indicates key rotation should be supported starting from SDK "
                        + "version %1$s, but a v3.1 block was not found"),

        /**
         * The v3 stripping protection attribute for rotation does not match the minimum SDK version
         * targeting rotation in the v3.1 signer block.
         *
         * <ul>
         * <li>Parameter 1: min SDK version supporting rotation from attribute ({@code Integer})
         * <li>Parameter 2: min SDK version supporting rotation from v3.1 block ({@code Integer})
         * </ul>
         */
        V31_ROTATION_MIN_SDK_MISMATCH(
                "The v3 signer indicates key rotation should be supported starting from SDK "
                        + "version %1$s, but the v3.1 block targets %2$s for rotation"),

        /**
         * The APK supports key rotation with SDK version targeting using v3.1, but the rotation min
         * SDK version stripping protection attribute was not written to the v3 signer.
         *
         * <ul>
         * <li>Parameter 1: min SDK version supporting rotation from v3.1 block ({@code Integer})
         * </ul>
         */
        V31_ROTATION_MIN_SDK_ATTR_MISSING(
                "APK supports key rotation starting from SDK version %1$s, but the v3 signer does"
                        + " not contain the attribute to detect if this signature is stripped"),

        /**
         * The APK contains a v3.1 signing block without a v3.0 block. The v3.1 block should only
         * be used for targeting rotation for a later SDK version; if an APK's minSdkVersion is the
         * same as the SDK version for rotation then this should be written to a v3.0 block.
         */
        V31_BLOCK_FOUND_WITHOUT_V3_BLOCK(
                "The APK contains a v3.1 signing block without a v3.0 base block"),

        /**
         * The APK contains a v3.0 signing block with a rotation-targets-dev-release attribute in
         * the signer; this attribute is only intended for v3.1 signers to indicate they should be
         * targeting the next development release that is using the SDK version of the previously
         * released platform SDK version.
         */
        V31_ROTATION_TARGETS_DEV_RELEASE_ATTR_ON_V3_SIGNER(
                "The rotation-targets-dev-release attribute is only supported on v3.1 signers; "
                        + "this attribute will be ignored by the platform in a v3.0 signer"),

        /**
         * The APK contains a v3.2 signing block, but the block does not contain the expected number
         * of signers.
         *
         * <ul>
         * <li>Parameter 1: number of signers in the v3.2 block ({@code int})
         * </ul>
         */
        V32_MISSING_DUAL_SIGNERS(
                "The v3.2 signature scheme must have exactly two signers, found %1$d"),

        /**
         * The APK contains a v3.2 signing block, but both of the signers in the block are the same
         * class of algorithms (both classical or both PQC).
         *
         * <ul>
         * <li>Parameter 1: Class of algorithm for both signers ('classical' or 'PQC')
         * ({@code String})
         * </ul>
         */
        V32_INCORRECT_ALGORITHM_PAIR(
                "The v3.2 signature scheme must have one classical signer and one PQC signer, "
                        + "found both %1$s"),

        /**
         * The APK contains a v3.2 signing block, but the signers are not targeting the same SDK
         * range.
         *
         * <ul>
         * <li>Parameter 1: Signer 1 min SDK version ({@code int})
         * <li>Parameter 2: Signer 1 max SDK version ({@code int})
         * <li>Parameter 3: Signer 2 min SDK version ({@code int})
         * <li>Parameter 4: Signer 2 max SDK version ({@code int})
         * </ul>
         */
        V32_SIG_INCONSISTENT_SDK_TARGETING(
                "Each signer in the v3.2 block must target the same SDK versions. Signer 1: %1$d "
                        + "- %2$d, Signer 2: %3$d - %4$d"),

        /**
         * The APK contains a v3.2 signing block, but the signers have a differing number of
         * certificates in their lineage.
         *
         * <ul>
         * <li>Parameter 1: Number of certificates in classical lineage ({@code int})
         * <li>Parameter 2: Number of certificates in PQC lineage ({@code int})
         * </ul>
         */
        V32_SIG_LINEAGE_MISMATCH_NUMBER_OF_CERTS(
                "The signers in the v3.2 block don't have the same number of certificates in "
                        + "their signing history; classical signer: %1$d, PQC signer: %2$d"),

        /**
         * The APK contains a v3.2 signing block and both signers have the same number of
         * certificates in their signing history, but the history diverges at a particular index.
         *
         * <ul>
         * <li>Parameter 1: Index at which the history diverges ({@code int})
         * <li>Parameter 2: Subject DN of the classical signer at the index ({@code String})
         * <li>Parameter 3: Subject DN of the PQC signer at the index ({@code String})
         * </ul>
         */
        V32_SIG_LINEAGE_MISMATCH_IN_HISTORY(
                "The signers in the v3.2 block don't have the same certificates in their history "
                        + "starting from index %1$d; classical signer: %2$s, PQC signer: %3$s"),

        /**
         * The APK contains a v3.2 signing block and both signers have the same certificates in
         * their history up through the specified index, but the capabilities of the signers at this
         * index diverge.
         *
         * <ul>
         * <li>Parameter 1: Index at which the history diverges ({@code int})
         * </ul>
         */
        V32_SIG_LINEAGE_MISMATCH_IN_CAPABILITIES(
                "The signers in the v3.2 block don't have the same capabilities in their history "
                        + "starting from index %1$d"),

        /**
         * The APK contains a v3.2 signing block, but one of the certificates from one of the
         * signer's history could not be parsed.
         *
         * <ul>
         * <li>Parameter 1: Exception message from failed certificate parsing ({@code String})
         * </ul>
         */
        V32_SIG_LINEAGE_MALFORMED_CERT(
                "One of the certificates in the v3.2 signing history could not be parsed due to "
                        + "the following exception: %1$s"),

        /**
         * The v3 / v3.1 stripping protection attribute for the hybrid block does not match the
         * minimum SDK version being targeted by the v3.2 signer block in the APK.
         *
         * <ul>
         * <li>Parameter 1: Version of signing block with mismatched attribute ({@code String})
         * <li>Parameter 2: min SDK version supporting hybrid from attribute ({@code int})
         * <li>Parameter 3: min SDK version supporting hybrid from v3.2 block ({@code int})
         * </ul>
         */
        V32_HYBRID_MIN_SDK_MISMATCH(
                "The v%1$s signer indicates a hybrid signer should be supported starting from SDK"
                        + " version %2$d, but the v3.2 block targets SDK version %3$d"),

        /**
         * The v3 / v3.1 stripping protection attribute for the hybrid block does not match the
         * maximum SDK version being targeted by the v3.2 signer block in the APK.
         *
         * <ul>
         * <li>Parameter 1: Version of signing block with mismatched attribute ({@code String})
         * <li>Parameter 2: max SDK version supporting hybrid from attribute ({@code int})
         * <li>Parameter 3: max SDK version supporting hybrid from v3.2 block ({@code int})
         * </ul>
         */
        V32_HYBRID_MAX_SDK_MISMATCH(
                "The v%1$s signer indicates a hybrid signer should be supported through SDK"
                        + " version %2$d, but the v3.2 block targets through SDK version %3$d"),

        /**
         * The v3 / v3.1 stripping protection attribute for the hybrid block is present, but a v3.2
         * signing block was not found.
         *
         * <ul>
         *   <li>Parameter 1: Version of signing block with hybrid attribute ({@code String})
         *   <li>Parameter 2: min SDK version supporting hybrid from attribute ({@code int})
         * </ul>
         */
        V32_BLOCK_MISSING(
                "The v%1$s signer indicates a hybrid signer should be supported starting from SDK"
                        + " version %2$d, but a v3.2 block was not found"),

        /**
         * The APK contains a v3.2 block, but the hybrid minimum SDK version stripping protection
         * attribute was not written to one of the v3 / v3.1 signer's additional attributes.
         *
         * <ul>
         * <li>Parameter 1: min SDK version supporting hybrid from v3.2 block ({@code int})
         * <li>Parameter 2: Version of signing block missing hybrid attribute (@code String})
         * </ul>
         */
        V32_HYBRID_MIN_SDK_ATTR_MISSING(
                "APK supports the v3.2 hybrid block starting from SDK version %1$d, but the v%2$s"
                        + " signer does not contain the minimum attribute to detect if this"
                        + " signature is stripped"),

        /**
         * The APK contains a v3.2 block, but the hybrid maximum SDK version stripping protection
         * attribute was not written to one of the v3 / v3.1 signer's additional attributes.
         *
         * <ul>
         * <li>Parameter 1: max SDK version supporting hybrid from v3.2 block ({@code int})
         * <li>Parameter 2: Version of signing block missing hybrid attribute ({@code String})
         * </ul>
         */
        V32_HYBRID_MAX_SDK_ATTR_MISSING(
                "APK supports the v3.2 hybrid block through SDK version %1$d, but the v%2$s signer"
                    + " does not contain the maximum SDK version attribute to detect if this"
                    + " signature is stripped"),

        /**
         * The V3.0 or V3.1 signature block has a hybrid max SDK version stripping protection
         * attribute without a corresponding min SDK version attribute.
         *
         * <ul>
         * <li>Parameter 1: max SDK version supporting hybrid from v3.2 block ({@code int})
         * <li>Parameter 2: Version of signing block missing min hybrid attribute ({@code String})
         * </ul>
         */
        V32_HYBRID_MAX_WITHOUT_MIN_SDK_ATTR(
                "The attribute containing the max SDK version supported by the hybrid block, "
                        + "%1$d, was included in the v%2$s signature scheme block without the "
                        + "corresponding min SDK version attribute"),

        /**
         * The APK contains a v3.2 block, but one of the signers failed signature verification. Both
         * signers should be checked for errors to determine the cause of the failure.
         */
        V32_HYBRID_SIGNER_ERROR(
                "The APK contains a v3.2 signature block, but an error was encountered with one "
                        + "of the hybrid signers"),

        /**
         * APK Signing Block contains an unknown entry.
         *
         * <ul>
         * <li>Parameter 1: entry ID ({@code Integer})</li>
         * </ul>
         */
        APK_SIG_BLOCK_UNKNOWN_ENTRY_ID("APK Signing Block contains unknown entry: ID %1$#x"),

        /**
         * Failed to parse this signer's signature record contained in the APK Signature Scheme
         * V4 signature.
         *
         * <ul>
         * <li>Parameter 1: record number (first record is {@code 1}) ({@code Integer})</li>
         * </ul>
         */
        V4_SIG_MALFORMED_SIGNERS(
                "V4 signature has malformed signer block"),

        /**
         * This APK Signature Scheme V4 signer contains a signature produced using an
         * unknown algorithm.
         *
         * <ul>
         * <li>Parameter 1: algorithm ID ({@code Integer})</li>
         * </ul>
         */
        V4_SIG_UNKNOWN_SIG_ALGORITHM(
                "V4 signature has unknown signing algorithm: %1$#x"),

        /**
         * This APK Signature Scheme V4 signer offers no signatures.
         */
        V4_SIG_NO_SIGNATURES(
                "V4 signature has no signature found"),

        /**
         * This APK Signature Scheme V4 signer offers signatures but none of them are
         * supported.
         */
        V4_SIG_NO_SUPPORTED_SIGNATURES(
                "V4 signature has no supported signature"),

        /**
         * APK Signature Scheme v3 signature over this signer's signed-data block did not verify.
         *
         * <ul>
         * <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})</li>
         * </ul>
         */
        V4_SIG_DID_NOT_VERIFY("%1$s signature over signed-data did not verify"),

        /**
         * An exception was encountered while verifying APK Signature Scheme v3 signature of this
         * signer.
         *
         * <ul>
         * <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})</li>
         * <li>Parameter 2: exception ({@code Throwable})</li>
         * </ul>
         */
        V4_SIG_VERIFY_EXCEPTION("Failed to verify %1$s signature: %2$s"),

        /**
         * Public key embedded in the APK Signature Scheme v4 signature of this signer could not be
         * parsed.
         *
         * <ul>
         * <li>Parameter 1: error details ({@code Throwable})</li>
         * </ul>
         */
        V4_SIG_MALFORMED_PUBLIC_KEY("Malformed public key: %1$s"),

        /**
         * This APK Signature Scheme V4 signer's certificate could not be parsed.
         *
         * <ul>
         * <li>Parameter 1: index ({@code 0}-based) of the certificate in the signer's list of
         *     certificates ({@code Integer})</li>
         * <li>Parameter 2: sequence number ({@code 1}-based) of the certificate in the signer's
         *     list of certificates ({@code Integer})</li>
         * <li>Parameter 3: error details ({@code Throwable})</li>
         * </ul>
         */
        V4_SIG_MALFORMED_CERTIFICATE(
                "V4 signature has malformed certificate"),

        /**
         * This APK Signature Scheme V4 signer offers no certificate.
         */
        V4_SIG_NO_CERTIFICATE("V4 signature has no certificate"),

        /**
         * This APK Signature Scheme V4 signer's public key listed in the signer's
         * certificate does not match the public key listed in the signature proto.
         *
         * <ul>
         * <li>Parameter 1: hex-encoded public key from certificate ({@code String})</li>
         * <li>Parameter 2: hex-encoded public key from signature proto ({@code String})</li>
         * </ul>
         */
        V4_SIG_PUBLIC_KEY_MISMATCH_BETWEEN_CERTIFICATE_AND_SIGNATURES_RECORD(
                "V4 signature has mismatched certificate and signature: <%1$s> vs <%2$s>"),

        /**
         * The APK's hash root (aka digest) does not match the hash root contained in the Signature
         * Scheme V4 signature.
         *
         * <ul>
         * <li>Parameter 1: content digest algorithm ({@link ContentDigestAlgorithm})</li>
         * <li>Parameter 2: hex-encoded expected digest of the APK ({@code String})</li>
         * <li>Parameter 3: hex-encoded actual digest of the APK ({@code String})</li>
         * </ul>
         */
        V4_SIG_APK_ROOT_DID_NOT_VERIFY(
                "V4 signature's hash tree root (content digest) did not verity"),

        /**
         * The APK's hash tree does not match the hash tree contained in the Signature
         * Scheme V4 signature.
         *
         * <ul>
         * <li>Parameter 1: content digest algorithm ({@link ContentDigestAlgorithm})</li>
         * <li>Parameter 2: hex-encoded expected hash tree of the APK ({@code String})</li>
         * <li>Parameter 3: hex-encoded actual hash tree of the APK ({@code String})</li>
         * </ul>
         */
        V4_SIG_APK_TREE_DID_NOT_VERIFY(
                "V4 signature's hash tree did not verity"),

        /**
         * Using more than one Signer to sign APK Signature Scheme V4 signature.
         */
        V4_SIG_MULTIPLE_SIGNERS(
                "V4 signature only supports one signer"),

        /**
         * V4.1 signature requires two signers to match the v3 and the v3.1.
         */
        V41_SIG_NEEDS_TWO_SIGNERS("V4.1 signature requires two signers"),

        /**
         * A post-quantum signature algorithm was used in a legacy V4.0 default signer slot or V4.1
         * {@code SigningInfoBlock}, where only classical algorithms are allowed.
         *
         * <ul>
         *   <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})
         * </ul>
         */
        V4_SIG_PQC_IN_LEGACY_SLOT(
                "PQC signature algorithm %1$s is not allowed in legacy V4.0/V4.1 signing info"),

        /**
         * The legacy V4 default signer is an all-empty placeholder, but no verified V4.1 or V4.2
         * signer was found.
         */
        V4_SIG_PLACEHOLDER_REQUIRES_SIGNER(
                "V4 placeholder default signer requires at least one verified V4.1 or V4.2 signer"),

        /**
         * A V4.1 {@code SigningInfoBlock} in the legacy header specifies a block ID other than the
         * V3.1 block ID ({@code 0x1b93ad61}).
         *
         * <ul>
         *   <li>Parameter 1: block ID ({@code Integer})
         * </ul>
         */
        V41_SIG_UNKNOWN_BLOCK_ID("V4.1 SigningInfoBlock has unexpected block ID: %1$#x"),

        /**
         * The V4.2 extension region trailer magic was present, but the region failed a framing
         * check and is ignored as absent.
         *
         * <ul>
         *   <li>Parameter 1: framing failure reason ({@code Object})
         * </ul>
         */
        V42_SIG_MALFORMED_EXTENSION_REGION(
                "V4.2 signature extension region is malformed (%1$s); ignoring extension region"),

        /**
         * A V4.2 extension region entry uses an unsupported {@code entry_version} and is skipped.
         *
         * <ul>
         *   <li>Parameter 1: block ID ({@code Integer})
         *   <li>Parameter 2: entry version ({@code Integer})
         * </ul>
         */
        V42_SIG_UNSUPPORTED_ENTRY_VERSION(
                "V4.2 extension entry for block ID %1$#x uses unsupported entry_version %2$d;"
                        + " skipping entry (a newer apksig may be required to verify it)"),

        /**
         * A V4.2 extension region entry with a supported {@code entry_version} could not be parsed.
         *
         * <ul>
         *   <li>Parameter 1: error details ({@code String})
         * </ul>
         */
        V42_SIG_MALFORMED_ENTRY("V4.2 signature extension entry could not be parsed: %1$s"),

        /**
         * No V4.2 extension region entry covers the SDK range required by an APK Signing Block
         * signer.
         *
         * <ul>
         *   <li>Parameter 1: block ID ({@code Integer})
         *   <li>Parameter 2: uncovered minimum SDK version ({@code Integer})
         *   <li>Parameter 3: uncovered maximum SDK version ({@code Integer})
         * </ul>
         */
        V42_SIG_MISSING_ENTRY_FOR_SIGNER(
                "No V4.2 signature extension entry covers SDK range [%2$d, %3$d] for block ID"
                        + " %1$#x"),

        /**
         * An APK is signed with both APK Signature Scheme v3.2 (targeting SDK 37) and v4. Android
         * 17 (SDK 37) rejects v4 signatures when a v3.2 hybrid signer is selected.
         *
         * <ul>
         *   <li>Parameter 1: hybrid signer minimum SDK version ({@code Integer})
         * </ul>
         */
        V42_SIG_HYBRID_TARGETS_SDK_37(
                "APK is signed with both APK Signature Scheme v3.2 (minSdkVersion %1$d) and v4;"
                        + " Android 17 (SDK 37) rejects v4 signatures when a v3.2 hybrid signer is"
                        + " selected"),

        /**
         * Two V4.2 extension region entries with the same block ID and entry version have
         * overlapping SDK ranges.
         *
         * <ul>
         *   <li>Parameter 1: block ID ({@code Integer})
         *   <li>Parameter 2: entry version ({@code Integer})
         *   <li>Parameter 3: first entry minSdkVersion ({@code Integer})
         *   <li>Parameter 4: first entry maxSdkVersion ({@code Integer})
         *   <li>Parameter 5: second entry minSdkVersion ({@code Integer})
         *   <li>Parameter 6: second entry maxSdkVersion ({@code Integer})
         * </ul>
         */
        V42_SIG_OVERLAPPING_ENTRIES(
                "V4.2 signature extension entries for block ID %1$#x (entry version %2$d) have"
                        + " overlapping SDK ranges: [%3$d, %4$d] and [%5$d, %6$d]"),

        /**
         * A V4.2 extension region entry does not contain the number of signers required by its APK
         * Signing Block signer.
         *
         * <ul>
         *   <li>Parameter 1: block ID ({@code Integer})
         *   <li>Parameter 2: actual signer count ({@code Integer})
         *   <li>Parameter 3: expected signer count ({@code Integer})
         * </ul>
         */
        V42_SIG_WRONG_SIGNER_COUNT(
                "V4.2 signature extension entry for block ID %1$#x has %2$d signer(s), expected"
                        + " %3$d"),

        /**
         * The V4 default signer slot holds a placeholder record, but a classical V2 or V3.0 signer
         * is active for at least part of the APK's supported SDK range.
         *
         * <ul>
         *   <li>Parameter 1: first SDK version requiring the default signer ({@code Integer})
         * </ul>
         */
        V42_SIG_PLACEHOLDER_DEFAULT_SIGNER_USED(
                "V4 signature uses a placeholder default signer, but a V2 or V3.0 classical signer"
                        + " is active for SDK version %1$d"),

        /**
         * A V4.2 extension region entry for the APK Signature Scheme v3.2 hybrid block does not
         * contain one classical signer and one PQC signer.
         *
         * <ul>
         *   <li>Parameter 1: duplicate signer type ({@code "classical"} or {@code "PQC"})
         *       ({@code String})
         * </ul>
         */
        V42_SIG_HYBRID_SIGNER_ROLES_MISMATCH(
                "V4.2 signature extension entry for v3.2 hybrid block must contain one classical"
                        + " and one PQC signer, but both signers are %1$s"),

        /**
         * A V4.2 extension region entry does not match any active APK Signing Block signer in the
         * verified SDK range.
         *
         * <ul>
         *   <li>Parameter 1: block ID ({@code Integer})
         *   <li>Parameter 2: entry minimum SDK version ({@code Integer})
         *   <li>Parameter 3: entry maximum SDK version ({@code Integer})
         * </ul>
         */
        V42_SIG_UNMATCHED_ENTRY(
                "V4.2 signature extension entry (block ID %1$#x, SDK %2$d..%3$d) does not match"
                        + " any active APK Signing Block signer"),

        /**
         * The signer used to sign APK Signature Scheme V2/V3 signature does not match the signer
         * used to sign APK Signature Scheme V4 signature.
         */
        V4_SIG_V2_V3_SIGNERS_MISMATCH(
                "V4 signature and V2/V3 signature have mismatched certificates"),

        /**
         * The v4 signature's digest does not match the digest from the corresponding v2 / v3
         * signature.
         *
         * <ul>
         *     <li>Parameter 1: Signature scheme of mismatched digest ({@code int})
         *     <li>Parameter 2: v2/v3 digest ({@code String})
         *     <li>Parameter 3: v4 digest ({@code String})
         * </ul>
         */
        V4_SIG_V2_V3_DIGESTS_MISMATCH(
                "V4 signature and V%1$d signature have mismatched digests, V%1$d digest: %2$s, V4"
                        + " digest: %3$s"),

        /**
         * The v4 signature does not contain the expected number of digests.
         *
         * <ul>
         *     <li>Parameter 1: Number of digests found ({@code int})
         * </ul>
         */
        V4_SIG_UNEXPECTED_DIGESTS(
                "V4 signature does not have the expected number of digests, found %1$d"),

        /**
         * The v4 signature format version isn't the same as the tool's current version, something
         * may go wrong.
         */
        V4_SIG_VERSION_NOT_CURRENT(
                "V4 signature format version %1$d is different from the tool's current "
                        + "version %2$d"),

        /**
         * The APK does not contain the source stamp certificate digest file nor the signature block
         * when verification expected a source stamp to be present.
         */
        SOURCE_STAMP_CERT_DIGEST_AND_SIG_BLOCK_MISSING(
                "Neither the source stamp certificate digest file nor the signature block are "
                        + "present in the APK"),

        /** APK contains SourceStamp file, but does not contain a SourceStamp signature. */
        SOURCE_STAMP_SIG_MISSING("No SourceStamp signature"),

        /**
         * SourceStamp's certificate could not be parsed.
         *
         * <ul>
         *   <li>Parameter 1: error details ({@code Throwable})
         * </ul>
         */
        SOURCE_STAMP_MALFORMED_CERTIFICATE("Malformed certificate: %1$s"),

        /** Failed to parse SourceStamp's signature. */
        SOURCE_STAMP_MALFORMED_SIGNATURE("Malformed SourceStamp signature"),

        /**
         * SourceStamp contains a signature produced using an unknown algorithm.
         *
         * <ul>
         *   <li>Parameter 1: algorithm ID ({@code Integer})
         * </ul>
         */
        SOURCE_STAMP_UNKNOWN_SIG_ALGORITHM("Unknown signature algorithm: %1$#x"),

        /**
         * An exception was encountered while verifying SourceStamp signature.
         *
         * <ul>
         *   <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})
         *   <li>Parameter 2: exception ({@code Throwable})
         * </ul>
         */
        SOURCE_STAMP_VERIFY_EXCEPTION("Failed to verify %1$s signature: %2$s"),

        /**
         * SourceStamp signature block did not verify.
         *
         * <ul>
         *   <li>Parameter 1: signature algorithm ({@link SignatureAlgorithm})
         * </ul>
         */
        SOURCE_STAMP_DID_NOT_VERIFY("%1$s signature over signed-data did not verify"),

        /** SourceStamp offers no signatures. */
        SOURCE_STAMP_NO_SIGNATURE("No signature"),

        /**
         * SourceStamp offers an unsupported signature.
         * <ul>
         *     <li>Parameter 1: list of {@link SignatureAlgorithm}s  in the source stamp
         *     signing block.
         *     <li>Parameter 2: {@code Exception} caught when attempting to obtain the list of
         *     supported signatures.
         * </ul>
         */
        SOURCE_STAMP_NO_SUPPORTED_SIGNATURE("Signature(s) {%1$s} not supported: %2$s"),

        /**
         * SourceStamp's certificate listed in the APK signing block does not match the certificate
         * listed in the SourceStamp file in the APK.
         *
         * <ul>
         *   <li>Parameter 1: SHA-256 hash of certificate from SourceStamp block in APK signing
         *       block ({@code String})
         *   <li>Parameter 2: SHA-256 hash of certificate from SourceStamp file in APK ({@code
         *       String})
         * </ul>
         */
        SOURCE_STAMP_CERTIFICATE_MISMATCH_BETWEEN_SIGNATURE_BLOCK_AND_APK(
                "Certificate mismatch between SourceStamp block in APK signing block and"
                        + " SourceStamp file in APK: <%1$s> vs <%2$s>"),

        /**
         * The APK contains a source stamp signature block without the expected certificate digest
         * in the APK contents.
         */
        SOURCE_STAMP_SIGNATURE_BLOCK_WITHOUT_CERT_DIGEST(
                "A source stamp signature block was found without a corresponding certificate "
                        + "digest in the APK"),

        /**
         * When verifying just the source stamp, the certificate digest in the APK does not match
         * the expected digest.
         * <ul>
         *     <li>Parameter 1: SHA-256 digest of the source stamp certificate in the APK.
         *     <li>Parameter 2: SHA-256 digest of the expected source stamp certificate.
         * </ul>
         */
        SOURCE_STAMP_EXPECTED_DIGEST_MISMATCH(
                "The source stamp certificate digest in the APK, %1$s, does not match the "
                        + "expected digest, %2$s"),

        /**
         * Source stamp block contains a malformed attribute.
         *
         * <ul>
         * <li>Parameter 1: attribute number (first attribute is {@code 1}) {@code Integer})</li>
         * </ul>
         */
        SOURCE_STAMP_MALFORMED_ATTRIBUTE("Malformed stamp attribute #%1$d"),

        /**
         * Source stamp block contains an unknown attribute.
         *
         * <ul>
         * <li>Parameter 1: attribute ID ({@code Integer})</li>
         * </ul>
         */
        SOURCE_STAMP_UNKNOWN_ATTRIBUTE("Unknown stamp attribute: ID %1$#x"),

        /**
         * Failed to parse the SigningCertificateLineage structure in the source stamp
         * attributes section.
         */
        SOURCE_STAMP_MALFORMED_LINEAGE("Failed to parse the SigningCertificateLineage "
                + "structure in the source stamp attributes section."),

        /**
         * The source stamp certificate does not match the terminal node in the provided
         * proof-of-rotation structure describing the stamp certificate history.
         */
        SOURCE_STAMP_POR_CERT_MISMATCH(
                "APK signing certificate differs from the associated certificate found in the "
                        + "signer's SigningCertificateLineage."),

        /**
         * The source stamp SigningCertificateLineage attribute contains a proof-of-rotation record
         * with signature(s) that did not verify.
         */
        SOURCE_STAMP_POR_DID_NOT_VERIFY("Source stamp SigningCertificateLineage attribute "
                + "contains a proof-of-rotation record with signature(s) that did not verify."),

        /**
         * The source stamp timestamp attribute has an invalid value (<= 0).
         * <ul>
         *     <li>Parameter 1: The invalid timestamp value.
         * </ul>
         */
        SOURCE_STAMP_INVALID_TIMESTAMP(
                "The source stamp"
                        + " timestamp attribute has an invalid value: %1$d"),

        /**
         * A signature scheme version that is not in the source stamp was provided to the verifier.
         * <ul>
         *     <li>Parameter 1: An int value representing the signature scheme version.
         * </ul>
         */
        SOURCE_STAMP_SIGNATURE_SCHEME_NOT_AVAILABLE(
                "No digests are available in the source stamp for signature scheme: %1$d"),

        /**
         * The APK could not be properly parsed due to a ZIP or APK format exception.
         * <ul>
         *     <li>Parameter 1: The {@code Exception} caught when attempting to parse the APK.
         * </ul>
         */
        MALFORMED_APK(
                "Malformed APK; the following exception was caught when attempting to parse the "
                        + "APK: %1$s"),

        /**
         * An unexpected exception was caught when attempting to verify the signature(s) within the
         * APK.
         * <ul>
         *     <li>Parameter 1: The {@code Exception} caught during verification.
         * </ul>
         */
        UNEXPECTED_EXCEPTION(
                "An unexpected exception was caught when verifying the signature: %1$s");

        private final String mFormat;

        Issue(String format) {
            mFormat = format;
        }

        /**
         * Returns the format string suitable for combining the parameters of this issue into a
         * readable string. See {@link java.util.Formatter} for format.
         */
        private String getFormat() {
            return mFormat;
        }
    }

    /**
     * {@link Issue} with associated parameters. {@link #toString()} produces a readable formatted
     * form.
     */
    public static class IssueWithParams extends ApkVerificationIssue {
        private final Issue mIssue;
        private final Object[] mParams;

        /**
         * Constructs a new {@code IssueWithParams} of the specified type and with provided
         * parameters.
         */
        public IssueWithParams(Issue issue, Object[] params) {
            super(issue.mFormat, params);
            mIssue = issue;
            mParams = params;
        }

        /**
         * Returns the type of this issue.
         */
        public Issue getIssue() {
            return mIssue;
        }

        /**
         * Returns the parameters of this issue.
         */
        public Object[] getParams() {
            return mParams.clone();
        }

        /**
         * Returns a readable form of this issue.
         */
        @Override
        public String toString() {
            return String.format(mIssue.getFormat(), mParams);
        }
    }

    /**
     * Wrapped around {@code byte[]} which ensures that {@code equals} and {@code hashCode} operate
     * on the contents of the arrays rather than on references.
     */
    private static class ByteArray {
        private final byte[] mArray;
        private final int mHashCode;

        private ByteArray(byte[] arr) {
            mArray = arr;
            mHashCode = Arrays.hashCode(mArray);
        }

        @Override
        public int hashCode() {
            return mHashCode;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ByteArray)) {
                return false;
            }
            ByteArray other = (ByteArray) obj;
            if (hashCode() != other.hashCode()) {
                return false;
            }
            if (!Arrays.equals(mArray, other.mArray)) {
                return false;
            }
            return true;
        }
    }

    /**
     * Builder of {@link ApkVerifier} instances.
     *
     * <p>The resulting verifier by default checks whether the APK will verify on all platform
     * versions supported by the APK, as specified by {@code android:minSdkVersion} attributes in
     * the APK's {@code AndroidManifest.xml}. The range of platform versions can be customized using
     * {@link #setMinCheckedPlatformVersion(int)} and {@link #setMaxCheckedPlatformVersion(int)}.
     */
    public static class Builder {
        private final File mApkFile;
        private final DataSource mApkDataSource;
        private File mV4SignatureFile;

        private Integer mMinSdkVersion;
        private int mMaxSdkVersion = Integer.MAX_VALUE;
        private boolean mVerifyAllSignatures = false;

        /**
         * Constructs a new {@code Builder} for verifying the provided APK file.
         */
        public Builder(File apk) {
            if (apk == null) {
                throw new NullPointerException("apk == null");
            }
            mApkFile = apk;
            mApkDataSource = null;
        }

        /**
         * Constructs a new {@code Builder} for verifying the provided APK.
         */
        public Builder(DataSource apk) {
            if (apk == null) {
                throw new NullPointerException("apk == null");
            }
            mApkDataSource = apk;
            mApkFile = null;
        }

        /**
         * Sets the oldest Android platform version for which the APK is verified. APK verification
         * will confirm that the APK is expected to install successfully on all known Android
         * platforms starting from the platform version with the provided API Level. The upper end
         * of the platform versions range can be modified via
         * {@link #setMaxCheckedPlatformVersion(int)}.
         *
         * <p>This method is useful for overriding the default behavior which checks that the APK
         * will verify on all platform versions supported by the APK, as specified by
         * {@code android:minSdkVersion} attributes in the APK's {@code AndroidManifest.xml}.
         *
         * @param minSdkVersion API Level of the oldest platform for which to verify the APK
         * @see #setMinCheckedPlatformVersion(int)
         */
        public Builder setMinCheckedPlatformVersion(int minSdkVersion) {
            mMinSdkVersion = minSdkVersion;
            return this;
        }

        /**
         * Sets the newest Android platform version for which the APK is verified. APK verification
         * will confirm that the APK is expected to install successfully on all platform versions
         * supported by the APK up until and including the provided version. The lower end
         * of the platform versions range can be modified via
         * {@link #setMinCheckedPlatformVersion(int)}.
         *
         * @param maxSdkVersion API Level of the newest platform for which to verify the APK
         * @see #setMinCheckedPlatformVersion(int)
         */
        public Builder setMaxCheckedPlatformVersion(int maxSdkVersion) {
            mMaxSdkVersion = maxSdkVersion;
            return this;
        }

        /**
         * Sets whether the verifier should verify all signature scheme versions present in the APK
         * regardless of whether they would actually apply to the APK's SDK range.
         *
         * <p>The verifier will still enforce that all necessary signatures are present for the
         * APK's SDK range, but it will allow the caller to see all signature scheme versions and
         * their corresponding signatures present in the APK without overriding the minSdkVersion.
         *
         * @param verifyAllSignatures whether the verifier should check for all signature scheme
         *     versions even if the APK's SDK range would never verify these signatures due to the
         *     presence of a later signature scheme
         */
        public Builder setVerifyAllSignatures(boolean verifyAllSignatures) {
            mVerifyAllSignatures = verifyAllSignatures;
            return this;
        }

        public Builder setV4SignatureFile(File v4SignatureFile) {
            mV4SignatureFile = v4SignatureFile;
            return this;
        }

        /**
         * Returns an {@link ApkVerifier} initialized according to the configuration of this
         * builder.
         */
        public ApkVerifier build() {
            return new ApkVerifier(
                    mApkFile,
                    mApkDataSource,
                    mV4SignatureFile,
                    mMinSdkVersion,
                    mMaxSdkVersion,
                    mVerifyAllSignatures);
        }
    }

    /**
     * Adapter for converting base {@link ApkVerificationIssue} instances to their {@link
     * IssueWithParams} equivalent.
     */
    public static class ApkVerificationIssueAdapter {
        private ApkVerificationIssueAdapter() {
        }

        // This field is visible for testing
        static final Map<Integer, Issue> sVerificationIssueIdToIssue = new HashMap<>();

        static {
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_MALFORMED_SIGNERS,
                    Issue.V2_SIG_MALFORMED_SIGNERS);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_NO_SIGNERS,
                    Issue.V2_SIG_NO_SIGNERS);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_MALFORMED_SIGNER,
                    Issue.V2_SIG_MALFORMED_SIGNER);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_MALFORMED_SIGNATURE,
                    Issue.V2_SIG_MALFORMED_SIGNATURE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_NO_SIGNATURES,
                    Issue.V2_SIG_NO_SIGNATURES);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_MALFORMED_CERTIFICATE,
                    Issue.V2_SIG_MALFORMED_CERTIFICATE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_NO_CERTIFICATES,
                    Issue.V2_SIG_NO_CERTIFICATES);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V2_SIG_MALFORMED_DIGEST,
                    Issue.V2_SIG_MALFORMED_DIGEST);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_MALFORMED_SIGNERS,
                    Issue.V3_SIG_MALFORMED_SIGNERS);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_NO_SIGNERS,
                    Issue.V3_SIG_NO_SIGNERS);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_MALFORMED_SIGNER,
                    Issue.V3_SIG_MALFORMED_SIGNER);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_MALFORMED_SIGNATURE,
                    Issue.V3_SIG_MALFORMED_SIGNATURE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_NO_SIGNATURES,
                    Issue.V3_SIG_NO_SIGNATURES);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_MALFORMED_CERTIFICATE,
                    Issue.V3_SIG_MALFORMED_CERTIFICATE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_NO_CERTIFICATES,
                    Issue.V3_SIG_NO_CERTIFICATES);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.V3_SIG_MALFORMED_DIGEST,
                    Issue.V3_SIG_MALFORMED_DIGEST);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_NO_SIGNATURE,
                    Issue.SOURCE_STAMP_NO_SIGNATURE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_MALFORMED_CERTIFICATE,
                    Issue.SOURCE_STAMP_MALFORMED_CERTIFICATE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_UNKNOWN_SIG_ALGORITHM,
                    Issue.SOURCE_STAMP_UNKNOWN_SIG_ALGORITHM);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_MALFORMED_SIGNATURE,
                    Issue.SOURCE_STAMP_MALFORMED_SIGNATURE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_DID_NOT_VERIFY,
                    Issue.SOURCE_STAMP_DID_NOT_VERIFY);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_VERIFY_EXCEPTION,
                    Issue.SOURCE_STAMP_VERIFY_EXCEPTION);
            sVerificationIssueIdToIssue.put(
                    ApkVerificationIssue.SOURCE_STAMP_EXPECTED_DIGEST_MISMATCH,
                    Issue.SOURCE_STAMP_EXPECTED_DIGEST_MISMATCH);
            sVerificationIssueIdToIssue.put(
                    ApkVerificationIssue.SOURCE_STAMP_SIGNATURE_BLOCK_WITHOUT_CERT_DIGEST,
                    Issue.SOURCE_STAMP_SIGNATURE_BLOCK_WITHOUT_CERT_DIGEST);
            sVerificationIssueIdToIssue.put(
                    ApkVerificationIssue.SOURCE_STAMP_CERT_DIGEST_AND_SIG_BLOCK_MISSING,
                    Issue.SOURCE_STAMP_CERT_DIGEST_AND_SIG_BLOCK_MISSING);
            sVerificationIssueIdToIssue.put(
                    ApkVerificationIssue.SOURCE_STAMP_NO_SUPPORTED_SIGNATURE,
                    Issue.SOURCE_STAMP_NO_SUPPORTED_SIGNATURE);
            sVerificationIssueIdToIssue.put(
                    ApkVerificationIssue
                            .SOURCE_STAMP_CERTIFICATE_MISMATCH_BETWEEN_SIGNATURE_BLOCK_AND_APK,
                    Issue.SOURCE_STAMP_CERTIFICATE_MISMATCH_BETWEEN_SIGNATURE_BLOCK_AND_APK);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.MALFORMED_APK,
                    Issue.MALFORMED_APK);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.UNEXPECTED_EXCEPTION,
                    Issue.UNEXPECTED_EXCEPTION);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_SIG_MISSING,
                    Issue.SOURCE_STAMP_SIG_MISSING);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_MALFORMED_ATTRIBUTE,
                    Issue.SOURCE_STAMP_MALFORMED_ATTRIBUTE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_UNKNOWN_ATTRIBUTE,
                    Issue.SOURCE_STAMP_UNKNOWN_ATTRIBUTE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_MALFORMED_LINEAGE,
                    Issue.SOURCE_STAMP_MALFORMED_LINEAGE);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_POR_CERT_MISMATCH,
                    Issue.SOURCE_STAMP_POR_CERT_MISMATCH);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_POR_DID_NOT_VERIFY,
                    Issue.SOURCE_STAMP_POR_DID_NOT_VERIFY);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.JAR_SIG_NO_SIGNATURES,
                    Issue.JAR_SIG_NO_SIGNATURES);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.JAR_SIG_PARSE_EXCEPTION,
                    Issue.JAR_SIG_PARSE_EXCEPTION);
            sVerificationIssueIdToIssue.put(ApkVerificationIssue.SOURCE_STAMP_INVALID_TIMESTAMP,
                    Issue.SOURCE_STAMP_INVALID_TIMESTAMP);
            sVerificationIssueIdToIssue.put(
                    ApkVerificationIssue.SOURCE_STAMP_SIGNATURE_SCHEME_NOT_AVAILABLE,
                    Issue.SOURCE_STAMP_SIGNATURE_SCHEME_NOT_AVAILABLE);
        }

        /**
         * Converts the provided {@code verificationIssues} to a {@code List} of corresponding
         * {@link IssueWithParams} instances.
         */
        public static List<IssueWithParams> getIssuesFromVerificationIssues(
                List<? extends ApkVerificationIssue> verificationIssues) {
            List<IssueWithParams> result = new ArrayList<>(verificationIssues.size());
            for (ApkVerificationIssue issue : verificationIssues) {
                if (issue instanceof IssueWithParams) {
                    result.add((IssueWithParams) issue);
                } else {
                    result.add(
                            new IssueWithParams(sVerificationIssueIdToIssue.get(issue.getIssueId()),
                                    issue.getParams()));
                }
            }
            return result;
        }
    }
}
