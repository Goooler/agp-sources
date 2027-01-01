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
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERITY_PADDING_BLOCK_ID;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V32;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_JAR_SIGNATURE_SCHEME;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.DEV_RELEASE;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.MIN_SDK_WITH_V31_SUPPORT;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.MIN_SDK_WITH_V3_SUPPORT;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.PROD_RELEASE;

import com.android.apksig.ApkSigner.HybridSignerConfig;
import com.android.apksig.apk.ApkFormatException;
import com.android.apksig.apk.ApkUtils;
import com.android.apksig.internal.apk.ApkSigningBlockUtils;
import com.android.apksig.internal.apk.ContentDigestAlgorithm;
import com.android.apksig.internal.apk.SignatureAlgorithm;
import com.android.apksig.internal.apk.SignatureInfo;
import com.android.apksig.internal.apk.stamp.V2SourceStampSigner;
import com.android.apksig.internal.apk.v1.DigestAlgorithm;
import com.android.apksig.internal.apk.v1.V1SchemeConstants;
import com.android.apksig.internal.apk.v1.V1SchemeSigner;
import com.android.apksig.internal.apk.v1.V1SchemeVerifier;
import com.android.apksig.internal.apk.v2.V2SchemeConstants;
import com.android.apksig.internal.apk.v2.V2SchemeSigner;
import com.android.apksig.internal.apk.v3.V3SchemeConstants;
import com.android.apksig.internal.apk.v3.V3SchemeSigner;
import com.android.apksig.internal.apk.v4.V4ExtensionRegion;
import com.android.apksig.internal.apk.v4.V4SchemeSigner;
import com.android.apksig.internal.apk.v4.V4Signature;
import com.android.apksig.internal.jar.ManifestParser;
import com.android.apksig.internal.util.AndroidSdkVersion;
import com.android.apksig.internal.util.Pair;
import com.android.apksig.internal.util.TeeDataSink;
import com.android.apksig.util.DataSink;
import com.android.apksig.util.DataSinks;
import com.android.apksig.util.DataSource;
import com.android.apksig.util.RunnablesExecutor;
import com.android.apksig.zip.ZipFormatException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SignatureException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Default implementation of {@link ApkSignerEngine}.
 *
 * <p>Use {@link Builder} to obtain instances of this engine.
 */
public class DefaultApkSignerEngine implements ApkSignerEngine {

    // IMPLEMENTATION NOTE: This engine generates a signed APK as follows:
    // 1. The engine asks its client to output input JAR entries which are not part of JAR
    //    signature.
    // 2. If JAR signing (v1 signing) is enabled, the engine inspects the output JAR entries to
    //    compute their digests, to be placed into output META-INF/MANIFEST.MF. It also inspects
    //    the contents of input and output META-INF/MANIFEST.MF to borrow the main section of the
    //    file. It does not care about individual (i.e., JAR entry-specific) sections. It then
    //    emits the v1 signature (a set of JAR entries) and asks the client to output them.
    // 3. If APK Signature Scheme v2 (v2 signing) is enabled, the engine emits an APK Signing Block
    //    from outputZipSections() and asks its client to insert this block into the output.
    // 4. If APK Signature Scheme v3 (v3 signing) is enabled, the engine includes it in the APK
    //    Signing BLock output from outputZipSections() and asks its client to insert this block
    //    into the output.  If both v2 and v3 signing is enabled, they are both added to the APK
    //    Signing Block before asking the client to insert it into the output.

    private final boolean mV1SigningEnabled;
    private final boolean mV2SigningEnabled;
    private final boolean mV3SigningEnabled;
    private final boolean mV4SigningEnabled;
    private final boolean mVerityEnabled;
    private final boolean mDebuggableApkPermitted;
    private final boolean mOtherSignersSignaturesPreserved;
    private final String mCreatedBy;
    private final List<SignerConfig> mSignerConfigs;
    private final List<SignerConfig> mTargetedSignerConfigs;
    private final SignerConfig mSourceStampSignerConfig;
    private final SigningCertificateLineage mSourceStampSigningCertificateLineage;
    private final boolean mSourceStampTimestampEnabled;
    private final HybridSignerConfig mHybridSignerConfig;
    private final int mMinSdkVersion;
    private final SigningCertificateLineage mSigningCertificateLineage;

    private List<byte[]> mPreservedV2Signers = Collections.emptyList();
    private List<Pair<byte[], Integer>> mPreservedSignatureBlocks = Collections.emptyList();

    private List<V1SchemeSigner.SignerConfig> mV1SignerConfigs = Collections.emptyList();
    private DigestAlgorithm mV1ContentDigestAlgorithm;

    private boolean mClosed;

    private boolean mV1SignaturePending;

    /** Names of JAR entries which this engine is expected to output as part of v1 signing. */
    private Set<String> mSignatureExpectedOutputJarEntryNames = Collections.emptySet();

    /** Requests for digests of output JAR entries. */
    private final Map<String, GetJarEntryDataDigestRequest> mOutputJarEntryDigestRequests =
            new HashMap<>();

    /** Digests of output JAR entries. */
    private final Map<String, byte[]> mOutputJarEntryDigests = new HashMap<>();

    /** Data of JAR entries emitted by this engine as v1 signature. */
    private final Map<String, byte[]> mEmittedSignatureJarEntryData = new HashMap<>();

    /** Requests for data of output JAR entries which comprise the v1 signature. */
    private final Map<String, GetJarEntryDataRequest> mOutputSignatureJarEntryDataRequests =
            new HashMap<>();
    /**
     * Request to obtain the data of MANIFEST.MF or {@code null} if the request hasn't been issued.
     */
    private GetJarEntryDataRequest mInputJarManifestEntryDataRequest;

    /**
     * Request to obtain the data of AndroidManifest.xml or {@code null} if the request hasn't been
     * issued.
     */
    private GetJarEntryDataRequest mOutputAndroidManifestEntryDataRequest;

    /**
     * Whether the package being signed is marked as {@code android:debuggable} or {@code null} if
     * this is not yet known.
     */
    private Boolean mDebuggable;

    /**
     * Request to output the emitted v1 signature or {@code null} if the request hasn't been issued.
     */
    private OutputJarSignatureRequestImpl mAddV1SignatureRequest;

    private boolean mV2SignaturePending;
    private boolean mV3SignaturePending;

    /**
     * Request to output the emitted v2 and/or v3 signature(s) {@code null} if the request hasn't
     * been issued.
     */
    private OutputApkSigningBlockRequestImpl mAddSigningBlockRequest;

    private RunnablesExecutor mExecutor = RunnablesExecutor.MULTI_THREADED;

    private final List<String> mWarnings = new ArrayList<>();

    /**
     * APK Signature Scheme v4 Merkle tree leaves computed along with the emitted v2 signature, or
     * {@code null} if v4 signing is disabled or the v2 signature hasn't been emitted.
     */
    private PrecomputedV4LeafHashes mPrecomputedV4LeafHashes;

    /**
     * A Set of block IDs to be discarded when requesting to preserve the original signatures.
     */
    private static final Set<Integer> DISCARDED_SIGNATURE_BLOCK_IDS;
    static {
        DISCARDED_SIGNATURE_BLOCK_IDS = new HashSet<>(3);
        // The verity padding block is recomputed on an
        // ApkSigningBlockUtils.ANDROID_COMMON_PAGE_ALIGNMENT_BYTES boundary.
        DISCARDED_SIGNATURE_BLOCK_IDS.add(VERITY_PADDING_BLOCK_ID);
        // The source stamp block is not currently preserved; appending a new signature scheme
        // block will invalidate the previous source stamp.
        DISCARDED_SIGNATURE_BLOCK_IDS.add(Constants.V1_SOURCE_STAMP_BLOCK_ID);
        DISCARDED_SIGNATURE_BLOCK_IDS.add(Constants.V2_SOURCE_STAMP_BLOCK_ID);
    }

    private DefaultApkSignerEngine(
            List<SignerConfig> signerConfigs,
            List<SignerConfig> targetedSignerConfigs,
            SignerConfig sourceStampSignerConfig,
            SigningCertificateLineage sourceStampSigningCertificateLineage,
            boolean sourceStampTimestampEnabled,
            HybridSignerConfig hybridSignerConfig,
            int minSdkVersion,
            boolean v1SigningEnabled,
            boolean v2SigningEnabled,
            boolean v3SigningEnabled,
            boolean v4SigningEnabled,
            boolean verityEnabled,
            boolean debuggableApkPermitted,
            boolean otherSignersSignaturesPreserved,
            String createdBy,
            SigningCertificateLineage signingCertificateLineage)
            throws InvalidKeyException {
        if (signerConfigs.isEmpty()
                && targetedSignerConfigs.isEmpty()
                && hybridSignerConfig == null) {
            throw new IllegalArgumentException("At least one signer config must be provided");
        }
        boolean hasBaseSigners = !signerConfigs.isEmpty() || !targetedSignerConfigs.isEmpty();
        // The V1 and V2 signature schemes can only be enabled in the presence of a base single
        // signer config.
        boolean shouldEnableV1 = v1SigningEnabled && hasBaseSigners;
        mV2SigningEnabled = v2SigningEnabled && hasBaseSigners;
        mV3SigningEnabled = v3SigningEnabled;
        mV4SigningEnabled = v4SigningEnabled;
        mVerityEnabled = verityEnabled;
        mV2SignaturePending = mV2SigningEnabled;
        mV3SignaturePending = v3SigningEnabled;
        mDebuggableApkPermitted = debuggableApkPermitted;
        mOtherSignersSignaturesPreserved = otherSignersSignaturesPreserved;
        mCreatedBy = createdBy;
        mSignerConfigs = signerConfigs;
        mTargetedSignerConfigs = targetedSignerConfigs;
        mSourceStampSignerConfig = sourceStampSignerConfig;
        mSourceStampSigningCertificateLineage = sourceStampSigningCertificateLineage;
        mSourceStampTimestampEnabled = sourceStampTimestampEnabled;
        mHybridSignerConfig = hybridSignerConfig;
        mMinSdkVersion = minSdkVersion;
        mSigningCertificateLineage = signingCertificateLineage;

        if (shouldEnableV1) {
            if (v3SigningEnabled) {

                // v3 signing only supports single signers, of which the oldest (first) will be the
                // one to use for v1 and v2 signing
                SignerConfig oldestConfig = !signerConfigs.isEmpty() ? signerConfigs.get(0)
                        : targetedSignerConfigs.get(0);

                // in the event of signing certificate changes, make sure we have the oldest in the
                // signing history to sign with v1
                if (signingCertificateLineage != null) {
                    SigningCertificateLineage subLineage =
                            signingCertificateLineage.getSubLineage(
                                    oldestConfig.mCertificates.get(0));
                    if (subLineage.size() != 1) {
                        throw new IllegalArgumentException(
                                "v1 signing enabled but the oldest signer in the"
                                    + " SigningCertificateLineage is missing.  Please provide the"
                                    + " oldest signer to enable v1 signing");
                    }
                }
                // If the oldest config is still a PQC signing key, then disable V1 signing.
                if (ApkSigningBlockUtils.isPqcSigner(oldestConfig.getCertificates())) {
                    shouldEnableV1 = false;
                } else {
                    createV1SignerConfigs(Collections.singletonList(oldestConfig), minSdkVersion);
                }
            } else {
                for (SignerConfig signerConfig : signerConfigs) {
                    if (ApkSigningBlockUtils.isPqcSigner(signerConfig.getCertificates())) {
                        shouldEnableV1 = false;
                        break;
                    }
                }
                if (shouldEnableV1) {
                    createV1SignerConfigs(signerConfigs, minSdkVersion);
                }
            }
        }
        mV1SigningEnabled = shouldEnableV1;
        mV1SignaturePending = shouldEnableV1;
    }

    private void createV1SignerConfigs(List<SignerConfig> signerConfigs, int minSdkVersion)
            throws InvalidKeyException {
        mV1SignerConfigs = new ArrayList<>(signerConfigs.size());
        Map<String, Integer> v1SignerNameToSignerIndex = new HashMap<>(signerConfigs.size());
        DigestAlgorithm v1ContentDigestAlgorithm = null;
        for (int i = 0; i < signerConfigs.size(); i++) {
            SignerConfig signerConfig = signerConfigs.get(i);
            List<X509Certificate> certificates = signerConfig.getCertificates();
            PublicKey publicKey = certificates.get(0).getPublicKey();

            String v1SignerName = V1SchemeSigner.getSafeSignerName(signerConfig.getName());
            // Check whether the signer's name is unique among all v1 signers
            Integer indexOfOtherSignerWithSameName = v1SignerNameToSignerIndex.put(v1SignerName, i);
            if (indexOfOtherSignerWithSameName != null) {
                throw new IllegalArgumentException(
                        "Signers #"
                                + (indexOfOtherSignerWithSameName + 1)
                                + " and #"
                                + (i + 1)
                                + " have the same name: "
                                + v1SignerName
                                + ". v1 signer names must be unique");
            }

            DigestAlgorithm v1SignatureDigestAlgorithm =
                    V1SchemeSigner.getSuggestedSignatureDigestAlgorithm(publicKey, minSdkVersion);
            V1SchemeSigner.SignerConfig v1SignerConfig = new V1SchemeSigner.SignerConfig();
            v1SignerConfig.name = v1SignerName;
            v1SignerConfig.keyConfig = signerConfig.getKeyConfig();
            v1SignerConfig.certificates = certificates;
            v1SignerConfig.signatureDigestAlgorithm = v1SignatureDigestAlgorithm;
            v1SignerConfig.deterministicDsaSigning = signerConfig.getDeterministicDsaSigning();
            // For digesting contents of APK entries and of MANIFEST.MF, pick the algorithm
            // of comparable strength to the digest algorithm used for computing the signature.
            // When there are multiple signers, pick the strongest digest algorithm out of their
            // signature digest algorithms. This avoids reducing the digest strength used by any
            // of the signers to protect APK contents.
            if (v1ContentDigestAlgorithm == null) {
                v1ContentDigestAlgorithm = v1SignatureDigestAlgorithm;
            } else {
                if (DigestAlgorithm.BY_STRENGTH_COMPARATOR.compare(
                                v1SignatureDigestAlgorithm, v1ContentDigestAlgorithm)
                        > 0) {
                    v1ContentDigestAlgorithm = v1SignatureDigestAlgorithm;
                }
            }
            mV1SignerConfigs.add(v1SignerConfig);
        }
        mV1ContentDigestAlgorithm = v1ContentDigestAlgorithm;
        mSignatureExpectedOutputJarEntryNames =
                V1SchemeSigner.getOutputEntryNames(mV1SignerConfigs);
    }

    private List<ApkSigningBlockUtils.SignerConfig> createV2SignerConfigs(
            boolean apkSigningBlockPaddingSupported) throws InvalidKeyException {
        List<ApkSigningBlockUtils.SignerConfig> signerConfigs;
        if (mV3SigningEnabled) {

            // v3 signing only supports single signers, of which the oldest (first) will be the one
            // to use for v1 and v2 signing
            signerConfigs = new ArrayList<>();

            SignerConfig oldestConfig = !mSignerConfigs.isEmpty() ? mSignerConfigs.get(0)
                    : mTargetedSignerConfigs.get(0);

            // first make sure that if we have signing certificate history that the oldest signer
            // corresponds to the oldest ancestor
            if (mSigningCertificateLineage != null) {
                SigningCertificateLineage subLineage =
                        mSigningCertificateLineage.getSubLineage(oldestConfig.mCertificates.get(0));
                if (subLineage.size() != 1) {
                    throw new IllegalArgumentException(
                            "v2 signing enabled but the oldest signer in"
                                    + " the SigningCertificateLineage is missing.  Please provide"
                                    + " the oldest signer to enable v2 signing.");
                }
            }
            signerConfigs.add(
                    createSigningBlockSignerConfig(
                            oldestConfig,
                            apkSigningBlockPaddingSupported,
                            ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2));
        } else {
            signerConfigs =
                    createSigningBlockSignerConfigs(
                            apkSigningBlockPaddingSupported,
                            ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2);
        }
        for (ApkSigningBlockUtils.SignerConfig config : signerConfigs) {
            if (ApkSigningBlockUtils.isPqcSigner(config.certificates)
                    && mMinSdkVersion < Constants.MIN_SDK_WITH_SINGLE_PQC_SUPPORT) {
                throw new InvalidKeyException(
                        "The V2 signature scheme does not currently support PQC signers");
            }
        }
        return signerConfigs;
    }

    private List<ApkSigningBlockUtils.SignerConfig> processV3Configs(
            List<ApkSigningBlockUtils.SignerConfig> rawConfigs) throws InvalidKeyException {
        // If the caller only specified targeted signing configs, ensure those configs cover the
        // full range for V3 support (or the APK's minSdkVersion if > P).
        int minRequiredV3SdkVersion = Math.max(AndroidSdkVersion.P, mMinSdkVersion);
        if (mSignerConfigs.isEmpty() &&
                mTargetedSignerConfigs.get(0).getMinSdkVersion() > minRequiredV3SdkVersion) {
            throw new IllegalArgumentException(
                    "The provided targeted signer configs do not cover the SDK range for V3 "
                            + "support; either provide the original signer or ensure a signer "
                            + "targets SDK version " + minRequiredV3SdkVersion);
        }

        List<ApkSigningBlockUtils.SignerConfig> processedConfigs = new ArrayList<>();

        // we have our configs, now touch them up to appropriately cover all SDK levels since APK
        // signature scheme v3 was introduced
        int currentMinSdk = Integer.MAX_VALUE;
        for (int i = rawConfigs.size() - 1; i >= 0; i--) {
            ApkSigningBlockUtils.SignerConfig config = rawConfigs.get(i);
            if (config.signatureAlgorithms == null) {
                // no valid algorithm was found for this signer, and we haven't yet covered all
                // platform versions, something's wrong
                String keyAlgorithm = config.certificates.get(0).getPublicKey().getAlgorithm();
                throw new InvalidKeyException(
                        "Unsupported key algorithm "
                                + keyAlgorithm
                                + " is "
                                + "not supported for APK Signature Scheme v3 signing");
            }
            if (i == rawConfigs.size() - 1) {
                // first go through the loop, config should support all future platform versions.
                // this assumes we don't deprecate support for signers in the future.  If we do,
                // this needs to change
                config.maxSdkVersion = Integer.MAX_VALUE;
            } else {
                // If the previous signer was targeting a development release, then the current
                // signer's maxSdkVersion should overlap with the previous signer's minSdkVersion
                // to ensure the current signer applies to the production release.
                ApkSigningBlockUtils.SignerConfig prevSigner =
                        processedConfigs.get(processedConfigs.size() - 1);
                if (prevSigner.signerTargetsDevRelease) {
                    config.maxSdkVersion = prevSigner.minSdkVersion;
                } else {
                    config.maxSdkVersion = currentMinSdk - 1;
                    if (config.maxSdkVersion < config.minSdkVersion) {
                        continue;
                    }
                }
            }
            // Truncate the lineage to the current signer if it is not the latest signer.
            X509Certificate signerCert = config.certificates.get(0);
            if (config.signingCertificateLineage != null
                    && !config.signingCertificateLineage.isCertificateLatestInLineage(signerCert)) {
                config.signingCertificateLineage =
                        config.signingCertificateLineage.getSubLineage(signerCert);
            }
            int algorithmMinSdkVersion = getMinSdkFromV3SignerConfig(config);
            // Ensure that the targeted SDK version for the signer is at least the platform SDK
            // version for which support is available. This is primarily intended for PQC signature
            // algorithms for which support was added after the V3 signature scheme.
            if (config.minSdkVersion == 0 || config.minSdkVersion < algorithmMinSdkVersion) {
                config.minSdkVersion = algorithmMinSdkVersion;
            }
            if (ApkSigningBlockUtils.isPqcSigner(config.certificates)
                    && config.minSdkVersion < Constants.MIN_SDK_WITH_SINGLE_PQC_SUPPORT) {
                String keyAlgorithm = config.certificates.get(0).getPublicKey().getAlgorithm();
                throw new InvalidKeyException(
                        "Post-quantum (PQC) key algorithm "
                                + keyAlgorithm
                                + " is only supported as part of a v3.2 hybrid signing config");
            }

            if (config.minSdkVersion == V3SchemeConstants.DEV_RELEASE) {
                // If the current signer is targeting the current development release, then set
                // the signer's minSdkVersion to the last production release and the flag indicating
                // this signer is targeting a dev release.
                config.minSdkVersion = V3SchemeConstants.PROD_RELEASE;
                config.signerTargetsDevRelease = true;
            }
            // we know that this config will be used, so add it to our result, order doesn't matter
            // at this point
            processedConfigs.add(config);
            currentMinSdk = config.minSdkVersion;
            if (config.signerTargetsDevRelease ? currentMinSdk < minRequiredV3SdkVersion
                    : currentMinSdk <= minRequiredV3SdkVersion) {
                // this satisfies all we need, stop here
                break;
            }
        }
        if (currentMinSdk > AndroidSdkVersion.P && currentMinSdk > mMinSdkVersion) {
            // we can't cover all desired SDK versions, abort
            throw new InvalidKeyException(
                    "Provided key algorithms not supported on all desired "
                            + "Android SDK versions");
        }

        return processedConfigs;
    }

    private List<ApkSigningBlockUtils.SignerConfig> createV3SignerConfigs(
            boolean apkSigningBlockPaddingSupported) throws InvalidKeyException {
        if (mSignerConfigs.isEmpty() && mTargetedSignerConfigs.isEmpty()) {
            return Collections.emptyList();
        }
        return processV3Configs(createSigningBlockSignerConfigs(apkSigningBlockPaddingSupported,
                ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3));
    }

    private List<ApkSigningBlockUtils.SignerConfig> processV31SignerConfigs(
            List<ApkSigningBlockUtils.SignerConfig> v3SignerConfigs) {
        // The V3.1 signature scheme supports SDK targeted signing config, but this scheme should
        // only be used when a separate signing config exists for the V3.0 block.
        if (v3SignerConfigs.size() == 1) {
            return null;
        }

        // When there are multiple signing configs, the signer with the minimum SDK version should
        // be used for the V3.0 block, and all other signers should be used for the V3.1 block.
        int signerMinSdkVersion = v3SignerConfigs.stream().mapToInt(
                signer -> signer.minSdkVersion).min().orElse(AndroidSdkVersion.P);
        List<ApkSigningBlockUtils.SignerConfig> v31SignerConfigs = new ArrayList<>();
        Iterator<ApkSigningBlockUtils.SignerConfig> v3SignerIterator = v3SignerConfigs.iterator();
        while (v3SignerIterator.hasNext()) {
            ApkSigningBlockUtils.SignerConfig signerConfig = v3SignerIterator.next();
            // If the signer config's minSdkVersion supports V3.1 and is not the min signer in the
            // list, then add it to the V3.1 signer configs and remove it from the V3.0 list. If
            // the signer is targeting the minSdkVersion as a development release, then it should
            // be included in V3.1 to allow the V3.0 block to target the production release of the
            // same SDK version.
            if (signerConfig.minSdkVersion >= MIN_SDK_WITH_V31_SUPPORT
                    && (signerConfig.minSdkVersion > signerMinSdkVersion
                    || (signerConfig.minSdkVersion >= signerMinSdkVersion
                            && signerConfig.signerTargetsDevRelease))) {
                v31SignerConfigs.add(signerConfig);
                v3SignerIterator.remove();
            }
        }
        return v31SignerConfigs;
    }

    private V4SchemeSigner.SignerConfig createV4SignerConfig(boolean includeExtensionEntries)
            throws InvalidKeyException {
        List<ApkSigningBlockUtils.SignerConfig> v4Configs = null;
        List<ApkSigningBlockUtils.SignerConfig> v41Configs = null;
        if (!mSignerConfigs.isEmpty() || !mTargetedSignerConfigs.isEmpty()) {
            v4Configs =
                    createSigningBlockSignerConfigs(
                            true, ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V4);
            if (v4Configs.size() != 1) {
                // V4 uses signer config to connect back to v3. Use the same filtering logic.
                v4Configs = processV3Configs(v4Configs);
            }
            v41Configs = processV31SignerConfigs(v4Configs);
            // TODO(b/462803851): Remove this once the V4 artifact size is increased in the
            // platform. Right now the platform has a maximum size of 8K for the V4 signing
            // artifact, but PQC signatures will put it over this limit. If any SignerConfig
            // instance is PQC, then throw the InvalidKeyException to disable the V4 signature.
            for (ApkSigningBlockUtils.SignerConfig signerConfig : v4Configs) {
                if (ApkSigningBlockUtils.isPqcSigner(signerConfig.certificates)) {
                    throw new InvalidKeyException(
                            "The V4 signature scheme does not currently support PQC signers");
                }
            }
            if (v41Configs != null) {
                for (ApkSigningBlockUtils.SignerConfig signerConfig : v41Configs) {
                    if (ApkSigningBlockUtils.isPqcSigner(signerConfig.certificates)) {
                        throw new InvalidKeyException(
                                "The V4 signature scheme does not currently support PQC signers");
                    }
                }
            }
        } else if (mHybridSignerConfig == null) {
            throw new InvalidKeyException("At least one signer config must be provided");
        } else if (!mV3SigningEnabled) {
            throw new InvalidKeyException(
                    "V4.2 hybrid extension entries require APK Signature Scheme v3 signing to be"
                            + " enabled");
        }

        List<V4SchemeSigner.ExtensionEntryConfig> extensionEntries = new ArrayList<>();
        if (includeExtensionEntries && mV3SigningEnabled && mHybridSignerConfig != null) {
            // Pass apkSigningBlockPaddingSupported=false so verity is disabled and each hybrid
            // signer config selects a single signature algorithm for V4 signing.
            List<ApkSigningBlockUtils.SignerConfig> hybridSignerConfigs =
                    createHybridSignerConfig(false);
            ApkSigningBlockUtils.SignerConfig firstHybrid = hybridSignerConfigs.get(0);
            int hybridFlags =
                    firstHybrid.signerTargetsDevRelease
                            ? V4ExtensionRegion.ENTRY_FLAG_TARGETS_DEV_RELEASE
                            : 0;
            extensionEntries.add(
                    new V4SchemeSigner.ExtensionEntryConfig(
                            V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID,
                            firstHybrid.minSdkVersion,
                            firstHybrid.maxSdkVersion,
                            hybridFlags,
                            hybridSignerConfigs));
        }
        if (includeExtensionEntries && v41Configs != null && !v41Configs.isEmpty()) {
            List<ApkSigningBlockUtils.SignerConfig> sortedV41 = new ArrayList<>(v41Configs);
            sortedV41.sort((a, b) -> {
                int cmp = Integer.compare(a.minSdkVersion, b.minSdkVersion);
                if (cmp != 0) {
                    return cmp;
                }
                return Boolean.compare(a.signerTargetsDevRelease, b.signerTargetsDevRelease);
            });
            // The first V3.1 signer is placed in the legacy V4.1 SigningInfoBlock; 2nd+ V3.1
            // signers are emitted as 0x1b93ad61 extension entries. Extension entries must never
            // overlap each other (platform selection stops at the first matching entry), while the
            // legacy V4.1 signer may share its maxSdkVersion boundary with a single dev-flagged
            // extension entry (which REL builds skip, falling back to the legacy V4.1 slot).
            for (int i = 0; i < sortedV41.size(); i++) {
                ApkSigningBlockUtils.SignerConfig a = sortedV41.get(i);
                for (int j = i + 1; j < sortedV41.size(); j++) {
                    ApkSigningBlockUtils.SignerConfig b = sortedV41.get(j);
                    if (a.minSdkVersion <= b.maxSdkVersion && b.minSdkVersion <= a.maxSdkVersion) {
                        boolean allowedLegacyToDevBoundary =
                                (i == 0)
                                        && !a.signerTargetsDevRelease
                                        && b.signerTargetsDevRelease
                                        && (a.maxSdkVersion == b.minSdkVersion)
                                        && (b.minSdkVersion >= AndroidSdkVersion.C);
                        if (allowedLegacyToDevBoundary) {
                            continue;
                        }
                        if (a.signerTargetsDevRelease || b.signerTargetsDevRelease) {
                            throw new InvalidKeyException(
                                    "V4.2 does not support V3.1 signers with overlapping SDK ranges"
                                            + " involving a development-release signer: ["
                                            + a.minSdkVersion
                                            + ", "
                                            + a.maxSdkVersion
                                            + "] and ["
                                            + b.minSdkVersion
                                            + ", "
                                            + b.maxSdkVersion
                                            + "]");
                        }
                        throw new InvalidKeyException(
                                "The V4 signature scheme does not support V3.1 signers with"
                                        + " overlapping SDK ranges");
                    }
                }
            }
            for (int i = 1; i < sortedV41.size(); i++) {
                ApkSigningBlockUtils.SignerConfig ext = sortedV41.get(i);
                int minAllowedExtSdk =
                        ext.signerTargetsDevRelease ? AndroidSdkVersion.C : AndroidSdkVersion.C + 1;
                if (ext.minSdkVersion < minAllowedExtSdk) {
                    if (ext.signerTargetsDevRelease) {
                        throw new InvalidKeyException(
                                "V4.2 only supports a development-release V3.1 extension entry"
                                        + " targeting encoded SDK >= "
                                        + AndroidSdkVersion.C
                                        + "; got "
                                        + ext.minSdkVersion);
                    }
                    throw new InvalidKeyException(
                            "The V4 signature scheme only supports one V3.1 signer targeting"
                                    + " SDK <= "
                                    + AndroidSdkVersion.C
                                    + "; additional V3.1 signers must target SDK >= "
                                    + (AndroidSdkVersion.C + 1));
                }
            }
            ApkSigningBlockUtils.SignerConfig firstV41 = sortedV41.get(0);
            // Always place the first V3.1 signer in the legacy V4.1 SigningInfoBlock (even when
            // its minSdkVersion >= 38) so SDK 38+ devices with the apk_v42_hybrid_signing flag OFF
            // can still verify the first V3.1 rotation, while 2nd+ V3.1 signers are emitted as
            // 0x1b93ad61 extension entries.
            v41Configs = Collections.singletonList(firstV41);
            for (int i = 1; i < sortedV41.size(); i++) {
                ApkSigningBlockUtils.SignerConfig extV41 = sortedV41.get(i);
                int extFlags =
                        extV41.signerTargetsDevRelease
                                ? V4ExtensionRegion.ENTRY_FLAG_TARGETS_DEV_RELEASE
                                : 0;
                extensionEntries.add(
                        new V4SchemeSigner.ExtensionEntryConfig(
                                V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID,
                                extV41.minSdkVersion,
                                extV41.maxSdkVersion,
                                extFlags,
                                Collections.singletonList(extV41)));
            }
        } else if (!includeExtensionEntries && v41Configs != null && v41Configs.size() > 1) {
            throw new InvalidKeyException(
                    "The V4 signature scheme does not support multiple V3.1 signers in"
                            + " produceV4Signature(DataSource, OutputStream); use"
                            + " produceV4SignatureArtifacts(DataSource)");
        }
        return new V4SchemeSigner.SignerConfig(v4Configs, v41Configs, extensionEntries);
    }

    private List<String> collectV42SignWarnings(V4SchemeSigner.SignerConfig v4SignerConfig) {
        List<String> warnings = new ArrayList<>();
        for (V4SchemeSigner.ExtensionEntryConfig entry : v4SignerConfig.extensionEntries) {
            if (entry.blockId == V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID
                    && !entry.signers.isEmpty()) {
                ApkSigningBlockUtils.SignerConfig firstHybrid = entry.signers.get(0);
                if (firstHybrid.minSdkVersion <= AndroidSdkVersion.C
                        && AndroidSdkVersion.C <= firstHybrid.maxSdkVersion
                        && !firstHybrid.signerTargetsDevRelease) {
                    String sdk37Warning =
                            "The V3.2 hybrid signing block targets SDK 37, which does not support"
                                + " V4.2 extension entries; Incremental V4 installations on SDK 37"
                                + " devices will fail unless the hybrid signer's minSdkVersion is"
                                + " set to 38 or higher.";
                    if (!warnings.contains(sdk37Warning)) {
                        warnings.add(sdk37Warning);
                    }
                }
            } else if (entry.blockId == V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID) {
                String v31ExtWarning =
                        "Multiple V3.1 rotated signers are configured with V4 signing; 2nd+ V3.1"
                            + " signers are placed in V4.2 extension entries (0x1b93ad61), which"
                            + " require the android.security.apk_v42_hybrid_signing flag to be"
                            + " enabled on SDK 38+ devices.";
                if (!warnings.contains(v31ExtWarning)) {
                    warnings.add(v31ExtWarning);
                }
            }
        }
        return warnings;
    }

    private ApkSigningBlockUtils.SignerConfig createSourceStampSignerConfig()
            throws InvalidKeyException {
        ApkSigningBlockUtils.SignerConfig config = createSigningBlockSignerConfig(
                mSourceStampSignerConfig,
                /* apkSigningBlockPaddingSupported= */ false,
                ApkSigningBlockUtils.VERSION_SOURCE_STAMP);
        if (mSourceStampSigningCertificateLineage != null) {
            config.signingCertificateLineage =
                    mSourceStampSigningCertificateLineage.getSubLineage(config.certificates.get(0));
        }
        return config;
    }

    private List<ApkSigningBlockUtils.SignerConfig> createHybridSignerConfig(
            boolean apkSigningBlockPaddingSupported) throws InvalidKeyException {
        ApkSigner.SignerConfig hybridClassicalSigner =
                mHybridSignerConfig.getClassicalSignerConfig();
        ApkSigningBlockUtils.SignerConfig classicalSignerConfig =
                createSigningBlockSignerConfig(
                        createEngineSignerConfig(
                                hybridClassicalSigner,
                                Math.max(
                                        mHybridSignerConfig.getMinSdkVersion(),
                                        V3SchemeConstants.MIN_SDK_WITH_V32_SUPPORT)),
                        apkSigningBlockPaddingSupported,
                        ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3);
        ApkSigner.SignerConfig hybridPqcSigner = mHybridSignerConfig.getPqcSignerConfig();
        ApkSigningBlockUtils.SignerConfig pqcSignerConfig =
                createSigningBlockSignerConfig(
                        createEngineSignerConfig(
                                hybridPqcSigner,
                                Math.max(
                                        mHybridSignerConfig.getMinSdkVersion(),
                                        V3SchemeConstants.MIN_SDK_WITH_V32_SUPPORT)),
                        apkSigningBlockPaddingSupported,
                        ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3);

        // Verify both of the signers have the same signing history.
        SigningCertificateLineage classicalLineage =
                classicalSignerConfig.signingCertificateLineage;
        SigningCertificateLineage pqcLineage = pqcSignerConfig.signingCertificateLineage;
        if (classicalLineage == null || pqcLineage == null) {
            if (classicalLineage != pqcLineage) {
                throw new IllegalStateException(
                        "The signers in the hybrid signer config do not have the same signing "
                                + "history");
            }
        } else {
            try {
                if (!classicalLineage.containsSameHistory(pqcLineage)) {
                    throw new IllegalStateException(
                            "The signers in the hybrid signer config do not have the same signing "
                                    + "history");
                }
            } catch (CertificateEncodingException e) {
                throw new IllegalStateException(
                        "A certificate in one of the hybrid signer's history could not be parsed: "
                                + e.getMessage(),
                        e);
            }
        }

        // Verify both of the signers are targeting the same minimum SDK version; the maximum is
        // not checked since it cannot be specified by the caller.
        if (classicalSignerConfig.minSdkVersion != pqcSignerConfig.minSdkVersion) {
            throw new IllegalStateException(
                    "When signing with the v3.2 signature scheme, both signers must target the "
                            + "same SDK range; classical: "
                            + classicalSignerConfig.minSdkVersion
                            + "-"
                            + mHybridSignerConfig.getMaxSdkVersion()
                            + ", PQC: "
                            + pqcSignerConfig.minSdkVersion
                            + "-"
                            + mHybridSignerConfig.getMaxSdkVersion());
        }
        // If the caller specified a later release than the first one supported by the PQC signature
        // algorithm, then use that version as the minimum for hybrid targeting.
        int hybridMinSdkVersion =
                Math.max(
                        getMinSdkFromV3SignerConfig(pqcSignerConfig),
                        pqcSignerConfig.minSdkVersion);
        boolean hybridTargetsDevRelease = hybridMinSdkVersion == DEV_RELEASE;
        if (hybridTargetsDevRelease) {
            hybridMinSdkVersion = PROD_RELEASE;
        }
        classicalSignerConfig.minSdkVersion = hybridMinSdkVersion;
        classicalSignerConfig.signerTargetsDevRelease = hybridTargetsDevRelease;
        classicalSignerConfig.maxSdkVersion = mHybridSignerConfig.getMaxSdkVersion();
        pqcSignerConfig.minSdkVersion = hybridMinSdkVersion;
        pqcSignerConfig.signerTargetsDevRelease = hybridTargetsDevRelease;
        pqcSignerConfig.maxSdkVersion = mHybridSignerConfig.getMaxSdkVersion();

        List<ApkSigningBlockUtils.SignerConfig> hybridSignerConfigs = new ArrayList<>(2);
        hybridSignerConfigs.add(classicalSignerConfig);
        hybridSignerConfigs.add(pqcSignerConfig);
        return hybridSignerConfigs;
    }

    private SignerConfig createEngineSignerConfig(
            ApkSigner.SignerConfig signerConfig, int signerMinSdkVersion) {
        SignerConfig.Builder signerConfigBuilder =
                new SignerConfig.Builder(
                        signerConfig.getName(),
                        signerConfig.getKeyConfig(),
                        signerConfig.getCertificates(),
                        signerConfig.getDeterministicDsaSigning());
        SigningCertificateLineage signerLineage = signerConfig.getSigningCertificateLineage();
        if (signerMinSdkVersion > 0) {
            signerConfigBuilder.setLineageForMinSdkVersion(signerLineage, signerMinSdkVersion);
        }
        return signerConfigBuilder.build();
    }

    private int getMinSdkFromV3SignerConfig(ApkSigningBlockUtils.SignerConfig signerConfig) {
        int min = Integer.MAX_VALUE;
        for (SignatureAlgorithm algorithm : signerConfig.signatureAlgorithms) {
            int current = algorithm.getMinSdkVersion();
            if (current < min) {
                min = current;
                if (current <= mMinSdkVersion || current <= AndroidSdkVersion.P) {
                    // this algorithm satisfies all of our needs, no need to keep looking
                    break;
                }
            }
        }
        if (signerConfig.signingCertificateLineage != null) {
            // Take the max of the two in case the lineage contains a signer that's only supported
            // on a later release than the current signer.
            min =
                    Math.max(
                            min,
                            signerConfig.signingCertificateLineage.getMinimumSupportedSdkVersion());
        }
        return min;
    }

    private List<ApkSigningBlockUtils.SignerConfig> createSigningBlockSignerConfigs(
            boolean apkSigningBlockPaddingSupported, int schemeId) throws InvalidKeyException {
        List<ApkSigningBlockUtils.SignerConfig> signerConfigs =
                new ArrayList<>(mSignerConfigs.size() + mTargetedSignerConfigs.size());
        for (int i = 0; i < mSignerConfigs.size(); i++) {
            SignerConfig signerConfig = mSignerConfigs.get(i);
            signerConfigs.add(
                    createSigningBlockSignerConfig(
                            signerConfig, apkSigningBlockPaddingSupported, schemeId));
        }
        if (schemeId >= VERSION_APK_SIGNATURE_SCHEME_V3) {
            for (int i = 0; i < mTargetedSignerConfigs.size(); i++) {
                SignerConfig signerConfig = mTargetedSignerConfigs.get(i);
                signerConfigs.add(
                        createSigningBlockSignerConfig(
                                signerConfig, apkSigningBlockPaddingSupported, schemeId));
            }
        }
        return signerConfigs;
    }

    private ApkSigningBlockUtils.SignerConfig createSigningBlockSignerConfig(
            SignerConfig signerConfig, boolean apkSigningBlockPaddingSupported, int schemeId)
            throws InvalidKeyException {
        List<X509Certificate> certificates = signerConfig.getCertificates();
        PublicKey publicKey = certificates.get(0).getPublicKey();

        ApkSigningBlockUtils.SignerConfig newSignerConfig = new ApkSigningBlockUtils.SignerConfig();
        newSignerConfig.keyConfig = signerConfig.getKeyConfig();
        newSignerConfig.certificates = certificates;
        newSignerConfig.minSdkVersion = signerConfig.getMinSdkVersion();
        newSignerConfig.signerTargetsDevRelease = signerConfig.getSignerTargetsDevRelease();
        newSignerConfig.signingCertificateLineage = signerConfig.getSigningCertificateLineage();

        switch (schemeId) {
            case ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2:
                newSignerConfig.signatureAlgorithms =
                        V2SchemeSigner.getSuggestedSignatureAlgorithms(
                                publicKey,
                                mMinSdkVersion,
                                apkSigningBlockPaddingSupported && mVerityEnabled,
                                signerConfig.getDeterministicDsaSigning());
                break;
            case ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3:
                try {
                    newSignerConfig.signatureAlgorithms =
                            V3SchemeSigner.getSuggestedSignatureAlgorithms(
                                    publicKey,
                                    mMinSdkVersion,
                                    apkSigningBlockPaddingSupported && mVerityEnabled,
                                    signerConfig.getDeterministicDsaSigning());
                } catch (InvalidKeyException e) {

                    // It is possible for a signer used for v1/v2 signing to not be allowed for use
                    // with v3 signing.  This is ok as long as there exists a more recent v3 signer
                    // that covers all supported platform versions.  Populate signatureAlgorithm
                    // with null, it will be cleaned-up in a later step.
                    newSignerConfig.signatureAlgorithms = null;
                }
                break;
            case ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V4:
                try {
                    newSignerConfig.signatureAlgorithms =
                            V4SchemeSigner.getSuggestedSignatureAlgorithms(
                                    publicKey, mMinSdkVersion, apkSigningBlockPaddingSupported,
                                    signerConfig.getDeterministicDsaSigning());
                } catch (InvalidKeyException e) {
                    // V4 is an optional signing schema, ok to proceed without.
                    newSignerConfig.signatureAlgorithms = null;
                }
                break;
            case ApkSigningBlockUtils.VERSION_SOURCE_STAMP:
                newSignerConfig.signatureAlgorithms =
                        Collections.singletonList(
                                SignatureAlgorithm.RSA_PKCS1_V1_5_WITH_SHA256);
                break;
            default:
                throw new IllegalArgumentException("Unknown APK Signature Scheme ID requested");
        }
        return newSignerConfig;
    }

    private boolean isDebuggable(String entryName) {
        return mDebuggableApkPermitted
                || !ApkUtils.ANDROID_MANIFEST_ZIP_ENTRY_NAME.equals(entryName);
    }

    /**
     * Initializes DefaultApkSignerEngine with the existing MANIFEST.MF. This reads existing digests
     * from the MANIFEST.MF file (they are assumed correct) and stores them for the final signature
     * without recalculation. This step has a significant performance benefit in case of incremental
     * build.
     *
     * <p>This method extracts and stored computed digest for every entry that it would compute it
     * for in the {@link #outputJarEntry(String)} method
     *
     * @param manifestBytes raw representation of MANIFEST.MF file
     * @param entryNames a set of expected entries names
     * @return set of entry names which were processed by the engine during the initialization, a
     *     subset of entryNames
     */
    @Override
    public Set<String> initWith(byte[] manifestBytes, Set<String> entryNames) {
        V1SchemeVerifier.Result result = new V1SchemeVerifier.Result();
        Pair<ManifestParser.Section, Map<String, ManifestParser.Section>> sections =
                V1SchemeVerifier.parseManifest(manifestBytes, entryNames, result);
        String alg = V1SchemeSigner.getJcaMessageDigestAlgorithm(mV1ContentDigestAlgorithm);
        for (Map.Entry<String, ManifestParser.Section> entry : sections.getSecond().entrySet()) {
            String entryName = entry.getKey();
            if (V1SchemeSigner.isJarEntryDigestNeededInManifest(entry.getKey())
                    && isDebuggable(entryName)) {

                V1SchemeVerifier.NamedDigest extractedDigest = null;
                Collection<V1SchemeVerifier.NamedDigest> digestsToVerify =
                        V1SchemeVerifier.getDigestsToVerify(
                                entry.getValue(), "-Digest", mMinSdkVersion, Integer.MAX_VALUE);
                for (V1SchemeVerifier.NamedDigest digestToVerify : digestsToVerify) {
                    if (digestToVerify.jcaDigestAlgorithm.equals(alg)) {
                        extractedDigest = digestToVerify;
                        break;
                    }
                }
                if (extractedDigest != null) {
                    mOutputJarEntryDigests.put(entryName, extractedDigest.digest);
                }
            }
        }
        return mOutputJarEntryDigests.keySet();
    }

    @Override
    public void setExecutor(RunnablesExecutor executor) {
        mExecutor = executor;
    }

    @Override
    public void inputApkSigningBlock(DataSource apkSigningBlock) {
        checkNotClosed();

        if ((apkSigningBlock == null) || (apkSigningBlock.size() == 0)) {
            return;
        }

        if (mOtherSignersSignaturesPreserved) {
            boolean schemeSignatureBlockPreserved = false;
            mPreservedSignatureBlocks = new ArrayList<>();
            try {
                List<Pair<byte[], Integer>> signatureBlocks =
                        ApkSigningBlockUtils.getApkSignatureBlocks(apkSigningBlock);
                for (Pair<byte[], Integer> signatureBlock : signatureBlocks) {
                    if (signatureBlock.getSecond() == Constants.APK_SIGNATURE_SCHEME_V2_BLOCK_ID) {
                        // If a V2 signature block is found and the engine is configured to use V2
                        // then save any of the previous signers that are not part of the current
                        // signing request.
                        if (mV2SigningEnabled) {
                            List<Pair<List<X509Certificate>, byte[]>> v2Signers =
                                    ApkSigningBlockUtils.getApkSignatureBlockSigners(
                                            signatureBlock.getFirst());
                            mPreservedV2Signers = new ArrayList<>(v2Signers.size());
                            for (Pair<List<X509Certificate>, byte[]> v2Signer : v2Signers) {
                                if (!isConfiguredWithSigner(v2Signer.getFirst())) {
                                    mPreservedV2Signers.add(v2Signer.getSecond());
                                    schemeSignatureBlockPreserved = true;
                                }
                            }
                        } else {
                            // else V2 signing is not enabled; save the entire signature block to be
                            // added to the final APK signing block.
                            mPreservedSignatureBlocks.add(signatureBlock);
                            schemeSignatureBlockPreserved = true;
                        }
                    } else if (signatureBlock.getSecond()
                            == Constants.APK_SIGNATURE_SCHEME_V3_BLOCK_ID) {
                        // Preserving other signers in the presence of a V3 signature block is only
                        // supported if the engine is configured to resign the APK with the V3
                        // signature scheme, and the V3 signer in the signature block is the same
                        // as the engine is configured to use.
                        if (!mV3SigningEnabled) {
                            throw new IllegalStateException(
                                    "Preserving an existing V3 signature is not supported");
                        }
                        List<Pair<List<X509Certificate>, byte[]>> v3Signers =
                                ApkSigningBlockUtils.getApkSignatureBlockSigners(
                                        signatureBlock.getFirst());
                        if (v3Signers.size() > 1) {
                            throw new IllegalArgumentException(
                                    "The provided APK signing block contains " + v3Signers.size()
                                            + " V3 signers; the V3 signature scheme only supports"
                                            + " one signer");
                        }
                        // If there is only a single V3 signer then ensure it is the signer
                        // configured to sign the APK.
                        if (v3Signers.size() == 1
                                && !isConfiguredWithSigner(v3Signers.get(0).getFirst())) {
                            throw new IllegalStateException(
                                    "The V3 signature scheme only supports one signer; a request "
                                            + "was made to preserve the existing V3 signature, "
                                            + "but the engine is configured to sign with a "
                                            + "different signer");
                        }
                    } else if (!DISCARDED_SIGNATURE_BLOCK_IDS.contains(
                            signatureBlock.getSecond())) {
                        mPreservedSignatureBlocks.add(signatureBlock);
                    }
                }
            } catch (ApkFormatException | CertificateException | IOException e) {
                throw new IllegalArgumentException("Unable to parse the provided signing block", e);
            }
            // Signature scheme V3+ only support a single signer; if the engine is configured to
            // sign with V3+ then ensure no scheme signature blocks have been preserved.
            if (mV3SigningEnabled && schemeSignatureBlockPreserved) {
                throw new IllegalStateException(
                        "Signature scheme V3+ only supports a single signer and cannot be "
                                + "appended to the existing signature scheme blocks");
            }
            return;
        }
    }

    /**
     * Returns whether the engine is configured to sign the APK with a signer using the specified
     * {@code signerCerts}.
     */
    private boolean isConfiguredWithSigner(List<X509Certificate> signerCerts) {
        for (SignerConfig signerConfig : mSignerConfigs) {
            if (signerCerts.containsAll(signerConfig.getCertificates())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public InputJarEntryInstructions inputJarEntry(String entryName) {
        checkNotClosed();

        InputJarEntryInstructions.OutputPolicy outputPolicy =
                getInputJarEntryOutputPolicy(entryName);
        switch (outputPolicy) {
            case SKIP:
                return new InputJarEntryInstructions(InputJarEntryInstructions.OutputPolicy.SKIP);
            case OUTPUT:
                return new InputJarEntryInstructions(InputJarEntryInstructions.OutputPolicy.OUTPUT);
            case OUTPUT_BY_ENGINE:
                if (V1SchemeConstants.MANIFEST_ENTRY_NAME.equals(entryName)) {
                    // We copy the main section of the JAR manifest from input to output. Thus, this
                    // invalidates v1 signature and we need to see the entry's data.
                    mInputJarManifestEntryDataRequest = new GetJarEntryDataRequest(entryName);
                    return new InputJarEntryInstructions(
                            InputJarEntryInstructions.OutputPolicy.OUTPUT_BY_ENGINE,
                            mInputJarManifestEntryDataRequest);
                }
                return new InputJarEntryInstructions(
                        InputJarEntryInstructions.OutputPolicy.OUTPUT_BY_ENGINE);
            default:
                throw new RuntimeException("Unsupported output policy: " + outputPolicy);
        }
    }

    @Override
    public InspectJarEntryRequest outputJarEntry(String entryName) {
        checkNotClosed();
        invalidateV2Signature();

        if (!isDebuggable(entryName)) {
            forgetOutputApkDebuggableStatus();
        }

        if (!mV1SigningEnabled) {
            // No need to inspect JAR entries when v1 signing is not enabled.
            if (!isDebuggable(entryName)) {
                // To reject debuggable APKs we need to inspect the APK's AndroidManifest.xml to
                // check whether it declares that the APK is debuggable
                mOutputAndroidManifestEntryDataRequest = new GetJarEntryDataRequest(entryName);
                return mOutputAndroidManifestEntryDataRequest;
            }
            return null;
        }
        // v1 signing is enabled

        if (V1SchemeSigner.isJarEntryDigestNeededInManifest(entryName)) {
            // This entry is covered by v1 signature. We thus need to inspect the entry's data to
            // compute its digest(s) for v1 signature.

            // TODO: Handle the case where other signer's v1 signatures are present and need to be
            // preserved. In that scenario we can't modify MANIFEST.MF and add/remove JAR entries
            // covered by v1 signature.
            invalidateV1Signature();
            GetJarEntryDataDigestRequest dataDigestRequest =
                    new GetJarEntryDataDigestRequest(
                            entryName,
                            V1SchemeSigner.getJcaMessageDigestAlgorithm(mV1ContentDigestAlgorithm));
            mOutputJarEntryDigestRequests.put(entryName, dataDigestRequest);
            mOutputJarEntryDigests.remove(entryName);

            if ((!mDebuggableApkPermitted)
                    && (ApkUtils.ANDROID_MANIFEST_ZIP_ENTRY_NAME.equals(entryName))) {
                // To reject debuggable APKs we need to inspect the APK's AndroidManifest.xml to
                // check whether it declares that the APK is debuggable
                mOutputAndroidManifestEntryDataRequest = new GetJarEntryDataRequest(entryName);
                return new CompoundInspectJarEntryRequest(
                        entryName, mOutputAndroidManifestEntryDataRequest, dataDigestRequest);
            }

            return dataDigestRequest;
        }

        if (mSignatureExpectedOutputJarEntryNames.contains(entryName)) {
            // This entry is part of v1 signature generated by this engine. We need to check whether
            // the entry's data is as output by the engine.
            invalidateV1Signature();
            GetJarEntryDataRequest dataRequest;
            if (V1SchemeConstants.MANIFEST_ENTRY_NAME.equals(entryName)) {
                dataRequest = new GetJarEntryDataRequest(entryName);
                mInputJarManifestEntryDataRequest = dataRequest;
            } else {
                // If this entry is part of v1 signature which has been emitted by this engine,
                // check whether the output entry's data matches what the engine emitted.
                dataRequest =
                        (mEmittedSignatureJarEntryData.containsKey(entryName))
                                ? new GetJarEntryDataRequest(entryName)
                                : null;
            }

            if (dataRequest != null) {
                mOutputSignatureJarEntryDataRequests.put(entryName, dataRequest);
            }
            return dataRequest;
        }

        // This entry is not covered by v1 signature and isn't part of v1 signature.
        return null;
    }

    @Override
    public InputJarEntryInstructions.OutputPolicy inputJarEntryRemoved(String entryName) {
        checkNotClosed();
        return getInputJarEntryOutputPolicy(entryName);
    }

    @Override
    public void outputJarEntryRemoved(String entryName) {
        checkNotClosed();
        invalidateV2Signature();
        if (!mV1SigningEnabled) {
            return;
        }

        if (V1SchemeSigner.isJarEntryDigestNeededInManifest(entryName)) {
            // This entry is covered by v1 signature.
            invalidateV1Signature();
            mOutputJarEntryDigests.remove(entryName);
            mOutputJarEntryDigestRequests.remove(entryName);
            mOutputSignatureJarEntryDataRequests.remove(entryName);
            return;
        }

        if (mSignatureExpectedOutputJarEntryNames.contains(entryName)) {
            // This entry is part of the v1 signature generated by this engine.
            invalidateV1Signature();
            return;
        }
    }

    @Override
    public OutputJarSignatureRequest outputJarEntries()
            throws ApkFormatException, InvalidKeyException, SignatureException,
                    NoSuchAlgorithmException {
        checkNotClosed();

        if (!mV1SignaturePending) {
            return null;
        }

        if ((mInputJarManifestEntryDataRequest != null)
                && (!mInputJarManifestEntryDataRequest.isDone())) {
            throw new IllegalStateException(
                    "Still waiting to inspect input APK's "
                            + mInputJarManifestEntryDataRequest.getEntryName());
        }

        for (GetJarEntryDataDigestRequest digestRequest : mOutputJarEntryDigestRequests.values()) {
            String entryName = digestRequest.getEntryName();
            if (!digestRequest.isDone()) {
                throw new IllegalStateException(
                        "Still waiting to inspect output APK's " + entryName);
            }
            mOutputJarEntryDigests.put(entryName, digestRequest.getDigest());
        }
        if (isEligibleForSourceStamp()) {
            MessageDigest messageDigest =
                    MessageDigest.getInstance(
                            V1SchemeSigner.getJcaMessageDigestAlgorithm(mV1ContentDigestAlgorithm));
            messageDigest.update(generateSourceStampCertificateDigest());
            mOutputJarEntryDigests.put(
                    SOURCE_STAMP_CERTIFICATE_HASH_ZIP_ENTRY_NAME, messageDigest.digest());
        }
        mOutputJarEntryDigestRequests.clear();

        for (GetJarEntryDataRequest dataRequest : mOutputSignatureJarEntryDataRequests.values()) {
            if (!dataRequest.isDone()) {
                throw new IllegalStateException(
                        "Still waiting to inspect output APK's " + dataRequest.getEntryName());
            }
        }

        List<Integer> apkSigningSchemeIds = new ArrayList<>();
        if (mV2SigningEnabled) {
            apkSigningSchemeIds.add(ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2);
        }
        if (mV3SigningEnabled) {
            apkSigningSchemeIds.add(ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3);
        }
        byte[] inputJarManifest =
                (mInputJarManifestEntryDataRequest != null)
                        ? mInputJarManifestEntryDataRequest.getData()
                        : null;
        if (isEligibleForSourceStamp()) {
            inputJarManifest =
                    V1SchemeSigner.generateManifestFile(
                                    mV1ContentDigestAlgorithm,
                                    mOutputJarEntryDigests,
                                    inputJarManifest)
                            .contents;
        }

        // Check whether the most recently used signature (if present) is still fine.
        checkOutputApkNotDebuggableIfDebuggableMustBeRejected();
        List<Pair<String, byte[]>> signatureZipEntries;
        if ((mAddV1SignatureRequest == null) || (!mAddV1SignatureRequest.isDone())) {
            try {
                signatureZipEntries =
                        V1SchemeSigner.sign(
                                mV1SignerConfigs,
                                mV1ContentDigestAlgorithm,
                                mOutputJarEntryDigests,
                                apkSigningSchemeIds,
                                inputJarManifest,
                                mCreatedBy);
            } catch (CertificateException e) {
                throw new SignatureException("Failed to generate v1 signature", e);
            }
        } else {
            V1SchemeSigner.OutputManifestFile newManifest =
                    V1SchemeSigner.generateManifestFile(
                            mV1ContentDigestAlgorithm, mOutputJarEntryDigests, inputJarManifest);
            byte[] emittedSignatureManifest =
                    mEmittedSignatureJarEntryData.get(V1SchemeConstants.MANIFEST_ENTRY_NAME);
            if (!Arrays.equals(newManifest.contents, emittedSignatureManifest)) {
                // Emitted v1 signature is no longer valid.
                try {
                    signatureZipEntries =
                            V1SchemeSigner.signManifest(
                                    mV1SignerConfigs,
                                    mV1ContentDigestAlgorithm,
                                    apkSigningSchemeIds,
                                    mCreatedBy,
                                    newManifest);
                } catch (CertificateException e) {
                    throw new SignatureException("Failed to generate v1 signature", e);
                }
            } else {
                // Emitted v1 signature is still valid. Check whether the signature is there in the
                // output.
                signatureZipEntries = new ArrayList<>();
                for (Map.Entry<String, byte[]> expectedOutputEntry :
                        mEmittedSignatureJarEntryData.entrySet()) {
                    String entryName = expectedOutputEntry.getKey();
                    byte[] expectedData = expectedOutputEntry.getValue();
                    GetJarEntryDataRequest actualDataRequest =
                            mOutputSignatureJarEntryDataRequests.get(entryName);
                    if (actualDataRequest == null) {
                        // This signature entry hasn't been output.
                        signatureZipEntries.add(Pair.of(entryName, expectedData));
                        continue;
                    }
                    byte[] actualData = actualDataRequest.getData();
                    if (!Arrays.equals(expectedData, actualData)) {
                        signatureZipEntries.add(Pair.of(entryName, expectedData));
                    }
                }
                if (signatureZipEntries.isEmpty()) {
                    // v1 signature in the output is valid
                    return null;
                }
                // v1 signature in the output is not valid.
            }
        }

        if (signatureZipEntries.isEmpty()) {
            // v1 signature in the output is valid
            mV1SignaturePending = false;
            return null;
        }

        List<OutputJarSignatureRequest.JarEntry> sigEntries =
                new ArrayList<>(signatureZipEntries.size());
        for (Pair<String, byte[]> entry : signatureZipEntries) {
            String entryName = entry.getFirst();
            byte[] entryData = entry.getSecond();
            sigEntries.add(new OutputJarSignatureRequest.JarEntry(entryName, entryData));
            mEmittedSignatureJarEntryData.put(entryName, entryData);
        }
        mAddV1SignatureRequest = new OutputJarSignatureRequestImpl(sigEntries);
        return mAddV1SignatureRequest;
    }

    @Deprecated
    @Override
    public OutputApkSigningBlockRequest outputZipSections(
            DataSource zipEntries, DataSource zipCentralDirectory, DataSource zipEocd)
            throws IOException, InvalidKeyException, SignatureException, NoSuchAlgorithmException {
        return outputZipSectionsInternal(zipEntries, zipCentralDirectory, zipEocd, false);
    }

    @Override
    public OutputApkSigningBlockRequest2 outputZipSections2(
            DataSource zipEntries, DataSource zipCentralDirectory, DataSource zipEocd)
            throws IOException, InvalidKeyException, SignatureException, NoSuchAlgorithmException {
        return outputZipSectionsInternal(zipEntries, zipCentralDirectory, zipEocd, true);
    }

    private OutputApkSigningBlockRequestImpl outputZipSectionsInternal(
            DataSource zipEntries,
            DataSource zipCentralDirectory,
            DataSource zipEocd,
            boolean apkSigningBlockPaddingSupported)
            throws IOException, InvalidKeyException, SignatureException, NoSuchAlgorithmException {
        checkNotClosed();
        checkV1SigningDoneIfEnabled();
        if (!mV2SigningEnabled && !mV3SigningEnabled && !isEligibleForSourceStamp()) {
            return null;
        }
        checkOutputApkNotDebuggableIfDebuggableMustBeRejected();

        // adjust to proper padding
        Pair<DataSource, Integer> paddingPair =
                ApkSigningBlockUtils.generateApkSigningBlockPadding(
                        zipEntries, apkSigningBlockPaddingSupported);
        DataSource beforeCentralDir = paddingPair.getFirst();
        int padSizeBeforeApkSigningBlock = paddingPair.getSecond();
        DataSource eocd = ApkSigningBlockUtils.copyWithModifiedCDOffset(beforeCentralDir, zipEocd);

        List<Pair<byte[], Integer>> signingSchemeBlocks = new ArrayList<>();
        ApkSigningBlockUtils.SigningSchemeBlockAndDigests v2SigningSchemeBlockAndDigests = null;
        ApkSigningBlockUtils.SigningSchemeBlockAndDigests v3SigningSchemeBlockAndDigests = null;
        ApkSigningBlockUtils.SigningSchemeBlockAndDigests v32SigningSchemeBlockAndDigests = null;
        // If the engine is configured to preserve previous signature blocks and any were found in
        // the existing APK signing block then add them to the list to be used to generate the
        // new APK signing block.
        if (mOtherSignersSignaturesPreserved && mPreservedSignatureBlocks != null
                && !mPreservedSignatureBlocks.isEmpty()) {
            signingSchemeBlocks.addAll(mPreservedSignatureBlocks);
        }

        // create APK Signature Scheme V2 Signature if requested
        if (mV2SigningEnabled) {
            invalidateV2Signature();
            List<ApkSigningBlockUtils.SignerConfig> v2SignerConfigs =
                    createV2SignerConfigs(apkSigningBlockPaddingSupported);
            byte[] v4LeafHashes = mV4SigningEnabled
                    ? ApkSigningBlockUtils.newVerityLeafHashes(beforeCentralDir.size())
                    : null;
            v2SigningSchemeBlockAndDigests =
                    V2SchemeSigner.generateApkSignatureSchemeV2Block(
                            mExecutor,
                            beforeCentralDir,
                            zipCentralDirectory,
                            eocd,
                            v2SignerConfigs,
                            mV3SigningEnabled,
                            mOtherSignersSignaturesPreserved ? mPreservedV2Signers : null,
                            v4LeafHashes);
            signingSchemeBlocks.add(v2SigningSchemeBlockAndDigests.signingSchemeBlock);
            if (v4LeafHashes != null) {
                mPrecomputedV4LeafHashes = new PrecomputedV4LeafHashes(
                        v4LeafHashes,
                        beforeCentralDir.size(),
                        v2SigningSchemeBlockAndDigests.signingSchemeBlock.getFirst());
            }
        }
        if (mV3SigningEnabled) {
            invalidateV3Signature();
            List<ApkSigningBlockUtils.SignerConfig> v3SignerConfigs =
                    createV3SignerConfigs(apkSigningBlockPaddingSupported);
            List<ApkSigningBlockUtils.SignerConfig> v31SignerConfigs = processV31SignerConfigs(
                    v3SignerConfigs);
            int v32MinSdkVersion = 0;
            int v32MaxSdkVersion = 0;
            if (mHybridSignerConfig != null) {
                List<ApkSigningBlockUtils.SignerConfig> hybridSignerConfigs =
                        createHybridSignerConfig(apkSigningBlockPaddingSupported);
                v32MinSdkVersion = hybridSignerConfigs.get(0).minSdkVersion;
                v32MaxSdkVersion = hybridSignerConfigs.get(0).maxSdkVersion;
                v32SigningSchemeBlockAndDigests =
                        new V3SchemeSigner.Builder(
                                        beforeCentralDir,
                                        zipCentralDirectory,
                                        eocd,
                                        hybridSignerConfigs)
                                .setRunnablesExecutor(mExecutor)
                                .setBlockId(V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID)
                                .build()
                                .generateApkSignatureSchemeV3BlockAndDigests();
                signingSchemeBlocks.add(v32SigningSchemeBlockAndDigests.signingSchemeBlock);
            }
            if (v31SignerConfigs != null && v31SignerConfigs.size() > 0) {
                V3SchemeSigner.Builder v31SignerBuilder =
                        new V3SchemeSigner.Builder(
                                        beforeCentralDir,
                                        zipCentralDirectory,
                                        eocd,
                                        v31SignerConfigs)
                                .setRunnablesExecutor(mExecutor)
                                .setBlockId(V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID);
                if (v32MinSdkVersion > 0) {
                    v31SignerBuilder.setMinSdkVersionForV32(v32MinSdkVersion);
                }
                if (v32MaxSdkVersion > 0) {
                    v31SignerBuilder.setMaxSdkVersionForV32(v32MaxSdkVersion);
                }
                ApkSigningBlockUtils.SigningSchemeBlockAndDigests v31SigningSchemeBlockAndDigests =
                        v31SignerBuilder.build().generateApkSignatureSchemeV3BlockAndDigests();
                signingSchemeBlocks.add(v31SigningSchemeBlockAndDigests.signingSchemeBlock);
            }
            if (!v3SignerConfigs.isEmpty()) {
                V3SchemeSigner.Builder builder =
                        new V3SchemeSigner.Builder(
                                        beforeCentralDir,
                                        zipCentralDirectory,
                                        eocd,
                                        v3SignerConfigs)
                                .setRunnablesExecutor(mExecutor)
                                .setBlockId(V3SchemeConstants.APK_SIGNATURE_SCHEME_V3_BLOCK_ID);
                if (v32MinSdkVersion > 0) {
                    builder.setMinSdkVersionForV32(v32MinSdkVersion);
                }
                if (v32MaxSdkVersion > 0) {
                    builder.setMaxSdkVersionForV32(v32MaxSdkVersion);
                }
                if (v31SignerConfigs != null && !v31SignerConfigs.isEmpty()) {
                    // The V3.1 stripping protection writes the minimum SDK version from the
                    // targeted signers as an additional attribute in the V3.0 signing block.
                    int minSdkVersionForV31 =
                            v31SignerConfigs.stream()
                                    .mapToInt(signer -> signer.minSdkVersion)
                                    .min()
                                    .orElse(MIN_SDK_WITH_V31_SUPPORT);
                    builder.setMinSdkVersionForV31(minSdkVersionForV31);
                }
                v3SigningSchemeBlockAndDigests =
                        builder.build().generateApkSignatureSchemeV3BlockAndDigests();
                signingSchemeBlocks.add(v3SigningSchemeBlockAndDigests.signingSchemeBlock);
            }
        }
        if (isEligibleForSourceStamp()) {
            ApkSigningBlockUtils.SignerConfig sourceStampSignerConfig =
                    createSourceStampSignerConfig();
            Map<Integer, Map<ContentDigestAlgorithm, byte[]>> signatureSchemeDigestInfos =
                    new HashMap<>();
            if (v32SigningSchemeBlockAndDigests != null) {
                signatureSchemeDigestInfos.put(
                        VERSION_APK_SIGNATURE_SCHEME_V32,
                        v32SigningSchemeBlockAndDigests.digestInfo);
            }
            if (mV3SigningEnabled && v3SigningSchemeBlockAndDigests != null) {
                signatureSchemeDigestInfos.put(
                        VERSION_APK_SIGNATURE_SCHEME_V3, v3SigningSchemeBlockAndDigests.digestInfo);
            }
            if (mV2SigningEnabled) {
                signatureSchemeDigestInfos.put(
                        VERSION_APK_SIGNATURE_SCHEME_V2, v2SigningSchemeBlockAndDigests.digestInfo);
            }
            if (mV1SigningEnabled) {
                Map<ContentDigestAlgorithm, byte[]> v1SigningSchemeDigests = new HashMap<>();
                try {
                    // Jar signing related variables must have been already populated at this point
                    // if V1 signing is enabled since it is happening before computations on the APK
                    // signing block (V2/V3/V4/SourceStamp signing).
                    byte[] inputJarManifest =
                            (mInputJarManifestEntryDataRequest != null)
                                    ? mInputJarManifestEntryDataRequest.getData()
                                    : null;
                    byte[] jarManifest =
                            V1SchemeSigner.generateManifestFile(
                                            mV1ContentDigestAlgorithm,
                                            mOutputJarEntryDigests,
                                            inputJarManifest)
                                    .contents;
                    // The digest of the jar manifest does not need to be computed in chunks due to
                    // the small size of the manifest.
                    v1SigningSchemeDigests.put(
                            ContentDigestAlgorithm.SHA256, computeSha256DigestBytes(jarManifest));
                } catch (ApkFormatException e) {
                    throw new RuntimeException("Failed to generate manifest file", e);
                }
                signatureSchemeDigestInfos.put(
                        VERSION_JAR_SIGNATURE_SCHEME, v1SigningSchemeDigests);
            }
            V2SourceStampSigner v2SourceStampSigner =
                    new V2SourceStampSigner.Builder(sourceStampSignerConfig,
                            signatureSchemeDigestInfos)
                            .setSourceStampTimestampEnabled(mSourceStampTimestampEnabled)
                            .build();
            signingSchemeBlocks.add(v2SourceStampSigner.generateSourceStampBlock());
        }

        // create APK Signing Block with v2 and/or v3 and/or SourceStamp blocks
        byte[] apkSigningBlock = ApkSigningBlockUtils.generateApkSigningBlock(signingSchemeBlocks);

        mAddSigningBlockRequest =
                new OutputApkSigningBlockRequestImpl(apkSigningBlock, padSizeBeforeApkSigningBlock);
        return mAddSigningBlockRequest;
    }

    @Override
    public void outputDone() {
        checkNotClosed();
        checkV1SigningDoneIfEnabled();
        checkSigningBlockDoneIfEnabled();
    }

    @Override
    public void signV4(DataSource dataSource, File outputFile, boolean ignoreFailures)
            throws SignatureException {
        mWarnings.clear();
        if (outputFile == null) {
            if (ignoreFailures) {
                return;
            }
            throw new SignatureException("Missing V4 output file.");
        }
        try {
            V4SchemeSigner.SignerConfig v4SignerConfig =
                    createV4SignerConfig(/* includeExtensionEntries= */ true);
            V4SchemeSigner.generateV4Signature(
                    mExecutor,
                    dataSource,
                    v4SignerConfig,
                    outputFile,
                    getPrecomputedV4LeafHashes(dataSource));
            for (String warning : collectV42SignWarnings(v4SignerConfig)) {
                if (!mWarnings.contains(warning)) {
                    mWarnings.add(warning);
                }
            }
        } catch (InvalidKeyException | IOException | NoSuchAlgorithmException e) {
            if (ignoreFailures) {
                return;
            }
            throw new SignatureException("V4 signing failed", e);
        }
    }

    /**
     * Generates the legacy V4 signature header ({@code version || hashing_info || signing_infos})
     * into {@code sigOutput} and returns the raw {@code verity_tree} bytes separately.
     *
     * <p>This method writes only the legacy header (at most 8,096 bytes) and never writes trailing
     * bytes after {@code signing_infos}. It throws {@link SignatureException} for hybrid-only
     * signer configurations (no classical V2/V3.0 signer) and for multi-V3.1 signer configurations.
     * For configurations that also produce a V4.2 extension region (such as hybrid + classical or
     * multiple V3.1 rotated signers), callers that need V4.2 support should use
     * {@link #produceV4SignatureArtifacts(DataSource)}.
     *
     * @param dataSource the signed APK contents
     * @param sigOutput destination stream for the legacy V4 signature header
     * @return the raw fs-verity Merkle tree ({@code verity_tree}) bytes
     * @throws SignatureException if {@code dataSource} or {@code sigOutput} is {@code null}, if the
     *     engine is configured with a hybrid-only or multi-V3.1 signer configuration, or if V4
     *     signing fails
     */
    public byte[] produceV4Signature(DataSource dataSource, OutputStream sigOutput)
            throws SignatureException {
        if (sigOutput == null) {
            throw new SignatureException("Missing V4 output streams.");
        }
        if (dataSource == null) {
            throw new SignatureException("Missing APK data source.");
        }
        if (mSignerConfigs.isEmpty()
                && mTargetedSignerConfigs.isEmpty()
                && mHybridSignerConfig != null) {
            String message =
                    "The V4 signature scheme does not support hybrid-only signer configurations in"
                            + " produceV4Signature(DataSource, OutputStream); use"
                            + " produceV4SignatureArtifacts(DataSource)";
            throw new SignatureException(message, new InvalidKeyException(message));
        }
        try {
            V4SchemeSigner.SignerConfig v4SignerConfig =
                    createV4SignerConfig(/* includeExtensionEntries= */ false);
            Pair<V4Signature, byte[]> pair =
                    V4SchemeSigner.generateV4Signature(
                            mExecutor,
                            dataSource,
                            v4SignerConfig,
                            getPrecomputedV4LeafHashes(dataSource));
            pair.getFirst().writeTo(sigOutput);
            return pair.getSecond();
        } catch (InvalidKeyException e) {
            if (e.getMessage() != null
                    && e.getMessage().contains("produceV4SignatureArtifacts(DataSource)")) {
                throw new SignatureException(e.getMessage(), e);
            }
            throw new SignatureException("V4 signing failed", e);
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new SignatureException("V4 signing failed", e);
        }
    }

    /**
     * Returns every APK Signature Scheme v4 / v4.2 artifact an installer or app store needs for
     * this APK: the legacy IncFS signature header, the V4.2 extension region (empty when absent),
     * the complete tree-elided on-device {@code <apk>.idsig} ({@code version || hashing_info ||
     * signing_infos || uint32(0) || extension_region}), and the raw fs-verity Merkle tree.
     *
     * @param dataSource the signed APK contents
     * @return a {@link V4SignatureArtifacts} containing defensive copies of each V4 artifact
     * @throws SignatureException if {@code dataSource} is {@code null} or if V4 signing fails
     */
    public V4SignatureArtifacts produceV4SignatureArtifacts(DataSource dataSource)
            throws SignatureException {
        if (dataSource == null) {
            throw new SignatureException("Missing APK data source.");
        }
        try {
            V4SchemeSigner.SignerConfig v4SignerConfig =
                    createV4SignerConfig(/* includeExtensionEntries= */ true);
            Pair<V4Signature, byte[]> pair =
                    V4SchemeSigner.generateV4Signature(
                            mExecutor,
                            dataSource,
                            v4SignerConfig,
                            getPrecomputedV4LeafHashes(dataSource));
            V4Signature sig = pair.getFirst();
            ByteArrayOutputStream incFsOut = new ByteArrayOutputStream();
            sig.writeTo(incFsOut);
            byte[] extensionRegion =
                    (sig.extensionRegion != null) ? sig.extensionRegion : new byte[0];
            ByteArrayOutputStream deviceIdsigOut = new ByteArrayOutputStream();
            V4SchemeSigner.writeTreeElided(sig, deviceIdsigOut);
            return new V4SignatureArtifacts(
                    incFsOut.toByteArray(),
                    extensionRegion,
                    deviceIdsigOut.toByteArray(),
                    pair.getSecond(),
                    collectV42SignWarnings(v4SignerConfig));
        } catch (InvalidKeyException | IOException | NoSuchAlgorithmException e) {
            throw new SignatureException("V4 signing failed", e);
        }
    }

    /**
     * Returns the APK Signature Scheme v4 Merkle tree leaves computed along with the emitted v2
     * signature, or {@code null} if there are none or {@code apk} is not the APK they were computed
     * for: the leaves are only valid if {@code apk} contains the emitted v2 signature, at the
     * offset where it was emitted.
     */
    private byte[] getPrecomputedV4LeafHashes(DataSource apk) {
        PrecomputedV4LeafHashes precomputed = mPrecomputedV4LeafHashes;
        if (precomputed == null) {
            return null;
        }
        try {
            SignatureInfo signatureInfo = ApkSigningBlockUtils.findSignature(
                    apk,
                    ApkUtils.findZipSections(apk),
                    V2SchemeConstants.APK_SIGNATURE_SCHEME_V2_BLOCK_ID,
                    null);
            if (signatureInfo.apkSigningBlockOffset != precomputed.dataSize
                    || !signatureInfo.signatureBlock.equals(
                            ByteBuffer.wrap(precomputed.v2SignatureBlock))) {
                return null;
            }
        } catch (ZipFormatException
                | ApkSigningBlockUtils.SignatureNotFoundException
                | IOException e) {
            return null;
        }
        return precomputed.leafHashes;
    }

    @Override
    public List<String> getWarnings() {
        return Collections.unmodifiableList(new ArrayList<>(mWarnings));
    }

    @Override
    public boolean isEligibleForSourceStamp() {
        return mSourceStampSignerConfig != null
                && (mV2SigningEnabled
                        || mV3SigningEnabled
                        || mV1SigningEnabled
                        || mHybridSignerConfig != null);
    }

    @Override
    public byte[] generateSourceStampCertificateDigest() throws SignatureException {
        if (mSourceStampSignerConfig.getCertificates().isEmpty()) {
            throw new SignatureException("No certificates configured for stamp");
        }
        try {
            return computeSha256DigestBytes(
                    mSourceStampSignerConfig.getCertificates().get(0).getEncoded());
        } catch (CertificateEncodingException e) {
            throw new SignatureException("Failed to encode source stamp certificate", e);
        }
    }

    @Override
    public void close() {
        mClosed = true;

        mAddV1SignatureRequest = null;
        mInputJarManifestEntryDataRequest = null;
        mOutputAndroidManifestEntryDataRequest = null;
        mDebuggable = null;
        mOutputJarEntryDigestRequests.clear();
        mOutputJarEntryDigests.clear();
        mEmittedSignatureJarEntryData.clear();
        mOutputSignatureJarEntryDataRequests.clear();

        mAddSigningBlockRequest = null;
    }

    private void invalidateV1Signature() {
        if (mV1SigningEnabled) {
            mV1SignaturePending = true;
        }
        invalidateV2Signature();
    }

    private void invalidateV2Signature() {
        if (mV2SigningEnabled) {
            mV2SignaturePending = true;
            mAddSigningBlockRequest = null;
            mPrecomputedV4LeafHashes = null;
        }
    }

    private void invalidateV3Signature() {
        if (mV3SigningEnabled) {
            mV3SignaturePending = true;
            mAddSigningBlockRequest = null;
        }
    }

    private void checkNotClosed() {
        if (mClosed) {
            throw new IllegalStateException("Engine closed");
        }
    }

    private void checkV1SigningDoneIfEnabled() {
        if (!mV1SignaturePending) {
            return;
        }

        if (mAddV1SignatureRequest == null) {
            throw new IllegalStateException(
                    "v1 signature (JAR signature) not yet generated. Skipped outputJarEntries()?");
        }
        if (!mAddV1SignatureRequest.isDone()) {
            throw new IllegalStateException(
                    "v1 signature (JAR signature) addition requested by outputJarEntries() hasn't"
                            + " been fulfilled");
        }
        for (Map.Entry<String, byte[]> expectedOutputEntry :
                mEmittedSignatureJarEntryData.entrySet()) {
            String entryName = expectedOutputEntry.getKey();
            byte[] expectedData = expectedOutputEntry.getValue();
            GetJarEntryDataRequest actualDataRequest =
                    mOutputSignatureJarEntryDataRequests.get(entryName);
            if (actualDataRequest == null) {
                throw new IllegalStateException(
                        "APK entry "
                                + entryName
                                + " not yet output despite this having been"
                                + " requested");
            } else if (!actualDataRequest.isDone()) {
                throw new IllegalStateException(
                        "Still waiting to inspect output APK's " + entryName);
            }
            byte[] actualData = actualDataRequest.getData();
            if (!Arrays.equals(expectedData, actualData)) {
                throw new IllegalStateException(
                        "Output APK entry " + entryName + " data differs from what was requested");
            }
        }
        mV1SignaturePending = false;
    }

    private void checkSigningBlockDoneIfEnabled() {
        if (!mV2SignaturePending && !mV3SignaturePending) {
            return;
        }
        if (mAddSigningBlockRequest == null) {
            throw new IllegalStateException(
                    "Signed APK Signing BLock not yet generated. Skipped outputZipSections()?");
        }
        if (!mAddSigningBlockRequest.isDone()) {
            throw new IllegalStateException(
                    "APK Signing Block addition of signature(s) requested by"
                            + " outputZipSections() hasn't been fulfilled yet");
        }
        mAddSigningBlockRequest = null;
        mV2SignaturePending = false;
        mV3SignaturePending = false;
    }

    private void checkOutputApkNotDebuggableIfDebuggableMustBeRejected() throws SignatureException {
        if (mDebuggableApkPermitted) {
            return;
        }

        try {
            if (isOutputApkDebuggable()) {
                throw new SignatureException(
                        "APK is debuggable (see android:debuggable attribute) and this engine is"
                                + " configured to refuse to sign debuggable APKs");
            }
        } catch (ApkFormatException e) {
            throw new SignatureException("Failed to determine whether the APK is debuggable", e);
        }
    }

    /**
     * Returns whether the output APK is debuggable according to its {@code android:debuggable}
     * declaration.
     */
    private boolean isOutputApkDebuggable() throws ApkFormatException {
        if (mDebuggable != null) {
            return mDebuggable;
        }

        if (mOutputAndroidManifestEntryDataRequest == null) {
            throw new IllegalStateException(
                    "Cannot determine debuggable status of output APK because "
                            + ApkUtils.ANDROID_MANIFEST_ZIP_ENTRY_NAME
                            + " entry contents have not yet been requested");
        }

        if (!mOutputAndroidManifestEntryDataRequest.isDone()) {
            throw new IllegalStateException(
                    "Still waiting to inspect output APK's "
                            + mOutputAndroidManifestEntryDataRequest.getEntryName());
        }
        mDebuggable =
                ApkUtils.getDebuggableFromBinaryAndroidManifest(
                        ByteBuffer.wrap(mOutputAndroidManifestEntryDataRequest.getData()));
        return mDebuggable;
    }

    private void forgetOutputApkDebuggableStatus() {
        mDebuggable = null;
    }

    /** Returns the output policy for the provided input JAR entry. */
    private InputJarEntryInstructions.OutputPolicy getInputJarEntryOutputPolicy(String entryName) {
        if (mSignatureExpectedOutputJarEntryNames.contains(entryName)) {
            return InputJarEntryInstructions.OutputPolicy.OUTPUT_BY_ENGINE;
        }
        if ((mOtherSignersSignaturesPreserved)
                || (V1SchemeSigner.isJarEntryDigestNeededInManifest(entryName))) {
            return InputJarEntryInstructions.OutputPolicy.OUTPUT;
        }
        return InputJarEntryInstructions.OutputPolicy.SKIP;
    }

    private static class OutputJarSignatureRequestImpl implements OutputJarSignatureRequest {
        private final List<JarEntry> mAdditionalJarEntries;
        private volatile boolean mDone;

        private OutputJarSignatureRequestImpl(List<JarEntry> additionalZipEntries) {
            mAdditionalJarEntries =
                    Collections.unmodifiableList(new ArrayList<>(additionalZipEntries));
        }

        @Override
        public List<JarEntry> getAdditionalJarEntries() {
            return mAdditionalJarEntries;
        }

        @Override
        public void done() {
            mDone = true;
        }

        private boolean isDone() {
            return mDone;
        }
    }

    @SuppressWarnings("deprecation")
    private static class OutputApkSigningBlockRequestImpl
            implements OutputApkSigningBlockRequest, OutputApkSigningBlockRequest2 {
        private final byte[] mApkSigningBlock;
        private final int mPaddingBeforeApkSigningBlock;
        private volatile boolean mDone;

        private OutputApkSigningBlockRequestImpl(byte[] apkSigingBlock, int paddingBefore) {
            mApkSigningBlock = apkSigingBlock.clone();
            mPaddingBeforeApkSigningBlock = paddingBefore;
        }

        @Override
        public byte[] getApkSigningBlock() {
            return mApkSigningBlock.clone();
        }

        @Override
        public void done() {
            mDone = true;
        }

        private boolean isDone() {
            return mDone;
        }

        @Override
        public int getPaddingSizeBeforeApkSigningBlock() {
            return mPaddingBeforeApkSigningBlock;
        }
    }

    /** APK Signature Scheme v4 Merkle tree leaves computed along with a v2 signature. */
    private static class PrecomputedV4LeafHashes {
        /** Leaves of the first {@code dataSize} bytes of the APK. */
        private final byte[] leafHashes;
        /** Size of the APK contents before the APK Signing Block, including padding. */
        private final long dataSize;
        /** APK Signature Scheme v2 block which was emitted along with the leaves. */
        private final byte[] v2SignatureBlock;

        private PrecomputedV4LeafHashes(byte[] leafHashes, long dataSize, byte[] v2SignatureBlock) {
            this.leafHashes = leafHashes;
            this.dataSize = dataSize;
            this.v2SignatureBlock = v2SignatureBlock;
        }
    }

    /** JAR entry inspection request which obtain the entry's uncompressed data. */
    private static class GetJarEntryDataRequest implements InspectJarEntryRequest {
        private final String mEntryName;
        private final Object mLock = new Object();

        private boolean mDone;
        private DataSink mDataSink;
        private ByteArrayOutputStream mDataSinkBuf;

        private GetJarEntryDataRequest(String entryName) {
            mEntryName = entryName;
        }

        @Override
        public String getEntryName() {
            return mEntryName;
        }

        @Override
        public DataSink getDataSink() {
            synchronized (mLock) {
                checkNotDone();
                if (mDataSinkBuf == null) {
                    mDataSinkBuf = new ByteArrayOutputStream();
                }
                if (mDataSink == null) {
                    mDataSink = DataSinks.asDataSink(mDataSinkBuf);
                }
                return mDataSink;
            }
        }

        @Override
        public void done() {
            synchronized (mLock) {
                if (mDone) {
                    return;
                }
                mDone = true;
            }
        }

        private boolean isDone() {
            synchronized (mLock) {
                return mDone;
            }
        }

        private void checkNotDone() throws IllegalStateException {
            synchronized (mLock) {
                if (mDone) {
                    throw new IllegalStateException("Already done");
                }
            }
        }

        private byte[] getData() {
            synchronized (mLock) {
                if (!mDone) {
                    throw new IllegalStateException("Not yet done");
                }
                return (mDataSinkBuf != null) ? mDataSinkBuf.toByteArray() : new byte[0];
            }
        }
    }

    /** JAR entry inspection request which obtains the digest of the entry's uncompressed data. */
    private static class GetJarEntryDataDigestRequest implements InspectJarEntryRequest {
        private final String mEntryName;
        private final String mJcaDigestAlgorithm;
        private final Object mLock = new Object();

        private boolean mDone;
        private DataSink mDataSink;
        private MessageDigest mMessageDigest;
        private byte[] mDigest;

        private GetJarEntryDataDigestRequest(String entryName, String jcaDigestAlgorithm) {
            mEntryName = entryName;
            mJcaDigestAlgorithm = jcaDigestAlgorithm;
        }

        @Override
        public String getEntryName() {
            return mEntryName;
        }

        @Override
        public DataSink getDataSink() {
            synchronized (mLock) {
                checkNotDone();
                if (mDataSink == null) {
                    mDataSink = DataSinks.asDataSink(getMessageDigest());
                }
                return mDataSink;
            }
        }

        private MessageDigest getMessageDigest() {
            synchronized (mLock) {
                if (mMessageDigest == null) {
                    try {
                        mMessageDigest = MessageDigest.getInstance(mJcaDigestAlgorithm);
                    } catch (NoSuchAlgorithmException e) {
                        throw new RuntimeException(
                                mJcaDigestAlgorithm + " MessageDigest not available", e);
                    }
                }
                return mMessageDigest;
            }
        }

        @Override
        public void done() {
            synchronized (mLock) {
                if (mDone) {
                    return;
                }
                mDone = true;
                mDigest = getMessageDigest().digest();
                mMessageDigest = null;
                mDataSink = null;
            }
        }

        private boolean isDone() {
            synchronized (mLock) {
                return mDone;
            }
        }

        private void checkNotDone() throws IllegalStateException {
            synchronized (mLock) {
                if (mDone) {
                    throw new IllegalStateException("Already done");
                }
            }
        }

        private byte[] getDigest() {
            synchronized (mLock) {
                if (!mDone) {
                    throw new IllegalStateException("Not yet done");
                }
                return mDigest.clone();
            }
        }
    }

    /** JAR entry inspection request which transparently satisfies multiple such requests. */
    private static class CompoundInspectJarEntryRequest implements InspectJarEntryRequest {
        private final String mEntryName;
        private final InspectJarEntryRequest[] mRequests;
        private final Object mLock = new Object();

        private DataSink mSink;

        private CompoundInspectJarEntryRequest(
                String entryName, InspectJarEntryRequest... requests) {
            mEntryName = entryName;
            mRequests = requests;
        }

        @Override
        public String getEntryName() {
            return mEntryName;
        }

        @Override
        public DataSink getDataSink() {
            synchronized (mLock) {
                if (mSink == null) {
                    DataSink[] sinks = new DataSink[mRequests.length];
                    for (int i = 0; i < sinks.length; i++) {
                        sinks[i] = mRequests[i].getDataSink();
                    }
                    mSink = new TeeDataSink(sinks);
                }
                return mSink;
            }
        }

        @Override
        public void done() {
            for (InspectJarEntryRequest request : mRequests) {
                request.done();
            }
        }
    }

    /**
     * Configuration of a signer.
     *
     * <p>Use {@link Builder} to obtain configuration instances.
     */
    public static class SignerConfig {
        private final String mName;
        private final KeyConfig mKeyConfig;
        private final List<X509Certificate> mCertificates;
        private final boolean mDeterministicDsaSigning;
        private final int mMinSdkVersion;
        private final boolean mSignerTargetsDevRelease;
        private final SigningCertificateLineage mSigningCertificateLineage;

        private SignerConfig(Builder builder) {
            mName = builder.mName;
            mKeyConfig = builder.mKeyConfig;
            mCertificates = Collections.unmodifiableList(new ArrayList<>(builder.mCertificates));
            mDeterministicDsaSigning = builder.mDeterministicDsaSigning;
            mMinSdkVersion = builder.mMinSdkVersion;
            mSignerTargetsDevRelease = builder.mSignerTargetsDevRelease;
            mSigningCertificateLineage = builder.mSigningCertificateLineage;
        }

        /** Returns the name of this signer. */
        public String getName() {
            return mName;
        }

        /**
         * Returns the signing key of this signer.
         *
         * @deprecated Use {@link #getKeyConfig()} instead of accessing a {@link PrivateKey}
         *     directly. If the user of ApkSigner is signing with a KMS instead of JCA, this method
         *     will return null.
         */
        @Deprecated
        public PrivateKey getPrivateKey() {
            return mKeyConfig.match(jca -> jca.privateKey, kms -> null);
        }

        public KeyConfig getKeyConfig() {
            return mKeyConfig;
        }

        /**
         * Returns the certificate(s) of this signer. The first certificate's public key corresponds
         * to this signer's private key.
         */
        public List<X509Certificate> getCertificates() {
            return mCertificates;
        }

        /**
         * If this signer is a DSA signer, whether or not the signing is done deterministically.
         */
        public boolean getDeterministicDsaSigning() {
            return mDeterministicDsaSigning;
        }

        /** Returns the minimum SDK version for which this signer should be used. */
        public int getMinSdkVersion() {
            return mMinSdkVersion;
        }

        /** Returns whether this signer targets a development release. */
        public boolean getSignerTargetsDevRelease() {
            return mSignerTargetsDevRelease;
        }

        /** Returns the {@link SigningCertificateLineage} for this signer. */
        public SigningCertificateLineage getSigningCertificateLineage() {
            return mSigningCertificateLineage;
        }

        /** Builder of {@link SignerConfig} instances. */
        public static class Builder {
            private final String mName;
            private final KeyConfig mKeyConfig;
            private final List<X509Certificate> mCertificates;
            private final boolean mDeterministicDsaSigning;
            private int mMinSdkVersion;
            private boolean mSignerTargetsDevRelease;
            private SigningCertificateLineage mSigningCertificateLineage;

            /**
             * Constructs a new {@code Builder}.
             *
             * @deprecated use {@link #Builder(String, KeyConfig, List)} instead
             * @param name signer's name. The name is reflected in the name of files comprising the
             *     JAR signature of the APK.
             * @param privateKey signing key
             * @param certificates list of one or more X.509 certificates. The subject public key of
             *     the first certificate must correspond to the {@code privateKey}.
             */
            @Deprecated
            public Builder(String name, PrivateKey privateKey, List<X509Certificate> certificates) {
                this(name, privateKey, certificates, false);
            }

            /**
             * Constructs a new {@code Builder}.
             *
             * @deprecated use {@link #Builder(String, KeyConfig, List, boolean)} instead
             * @param name signer's name. The name is reflected in the name of files comprising the
             *     JAR signature of the APK.
             * @param privateKey signing key
             * @param certificates list of one or more X.509 certificates. The subject public key of
             *     the first certificate must correspond to the {@code privateKey}.
             * @param deterministicDsaSigning When signing using DSA, whether or not the
             *     deterministic signing algorithm variant (RFC6979) should be used.
             */
            @Deprecated
            public Builder(
                    String name,
                    PrivateKey privateKey,
                    List<X509Certificate> certificates,
                    boolean deterministicDsaSigning) {
                if (name.isEmpty()) {
                    throw new IllegalArgumentException("Empty name");
                }
                mName = name;
                mKeyConfig = new KeyConfig.Jca(privateKey);
                mCertificates = new ArrayList<>(certificates);
                mDeterministicDsaSigning = deterministicDsaSigning;
            }

            /**
             * Constructs a new {@code Builder}.
             *
             * @param name signer's name. The name is reflected in the name of files comprising the
             *     JAR signature of the APK.
             * @param keyConfig signing key configuration.
             * @param certificates list of one or more X.509 certificates. The subject public key of
             *     the first certificate must correspond to the {@code privateKey}.
             */
            public Builder(String name, KeyConfig keyConfig, List<X509Certificate> certificates) {
                this(name, keyConfig, certificates, false);
            }

            /**
             * Constructs a new {@code Builder}.
             *
             * @param name signer's name. The name is reflected in the name of files comprising the
             *     JAR signature of the APK.
             * @param keyConfig signing key configuration
             * @param certificates list of one or more X.509 certificates. The subject public key of
             *     the first certificate must correspond to the {@code privateKey}.
             * @param deterministicDsaSigning When signing using DSA, whether or not the
             *     deterministic signing algorithm variant (RFC6979) should be used.
             */
            public Builder(
                    String name,
                    KeyConfig keyConfig,
                    List<X509Certificate> certificates,
                    boolean deterministicDsaSigning) {
                if (name.isEmpty()) {
                    throw new IllegalArgumentException("Empty name");
                }
                mName = name;
                mKeyConfig = keyConfig;
                mCertificates = new ArrayList<>(certificates);
                mDeterministicDsaSigning = deterministicDsaSigning;
            }

            /** @see #setLineageForMinSdkVersion(SigningCertificateLineage, int) */
            public Builder setMinSdkVersion(int minSdkVersion) {
                return setLineageForMinSdkVersion(null, minSdkVersion);
            }

            /**
             * Sets the specified {@code minSdkVersion} as the minimum Android platform version
             * (API level) for which the provided {@code lineage} (where applicable) should be used
             * to produce the APK's signature. This method is useful if callers want to specify a
             * particular rotated signer or lineage with restricted capabilities for later
             * platform releases.
             *
             * <p><em>Note:</em>>The V1 and V2 signature schemes do not support key rotation and
             * signing lineages with capabilities; only an app's original signer(s) can be used for
             * the V1 and V2 signature blocks. Because of this, only a value of {@code
             * minSdkVersion} >= 28 (Android P) where support for the V3 signature scheme was
             * introduced can be specified.
             *
             * <p><em>Note:</em>Due to limitations with platform targeting in the V3.0 signature
             * scheme, specifying a {@code minSdkVersion} value <= 32 (Android Sv2) will result in
             * the current {@code SignerConfig} being used in the V3.0 signing block and applied to
             * Android P through at least Sv2 (and later depending on the {@code minSdkVersion} for
             * subsequent {@code SignerConfig} instances). Because of this, only a single {@code
             * SignerConfig} can be instantiated with a minimum SDK version <= 32.
             *
             * @param lineage the {@code SigningCertificateLineage} to target the specified {@code
             *                minSdkVersion}
             * @param minSdkVersion the minimum SDK version for which this {@code SignerConfig}
             *                      should be used
             * @return this {@code Builder} instance
             *
             * @throws IllegalArgumentException if the provided {@code minSdkVersion} < 28 or the
             * certificate provided in the constructor is not in the specified {@code lineage}.
             */
            public Builder setLineageForMinSdkVersion(SigningCertificateLineage lineage,
                    int minSdkVersion) {
                if (minSdkVersion < AndroidSdkVersion.P) {
                    throw new IllegalArgumentException(
                            "SDK targeted signing config is only supported with the V3 signature "
                                    + "scheme on Android P (SDK version "
                                    + AndroidSdkVersion.P + ") and later");
                }
                if (minSdkVersion < MIN_SDK_WITH_V31_SUPPORT) {
                    minSdkVersion = AndroidSdkVersion.P;
                }
                mMinSdkVersion = minSdkVersion;
                // If a lineage is provided, ensure the signing certificate for this signer is in
                // the lineage; in the case of multiple signing certificates, the first is always
                // used in the lineage.
                if (lineage != null && !lineage.isCertificateInLineage(mCertificates.get(0))) {
                    throw new IllegalArgumentException(
                            "The provided lineage does not contain the signing certificate, "
                                    + mCertificates.get(0).getSubjectDN()
                                    + ", for this SignerConfig");
                }
                mSigningCertificateLineage = lineage;
                return this;
            }

            /**
             * Sets whether this signer's min SDK version is intended to target a development
             * release.
             *
             * <p>This is primarily required for a signer testing on a platform's development
             * release; however, it is recommended that signer's use the latest development SDK
             * version instead of explicitly specifying this boolean. This class will properly
             * handle an SDK that is currently targeting a development release and will use the
             * finalized SDK version on release.
             */
            private Builder setSignerTargetsDevRelease(boolean signerTargetsDevRelease) {
                if (signerTargetsDevRelease && mMinSdkVersion < MIN_SDK_WITH_V31_SUPPORT) {
                    throw new IllegalArgumentException(
                            "Rotation can only target a development release for signers targeting "
                                    + MIN_SDK_WITH_V31_SUPPORT + " or later");
                }
                mSignerTargetsDevRelease = signerTargetsDevRelease;
                return this;
            }

            /**
             * Returns a new {@code SignerConfig} instance configured based on the configuration of
             * this builder.
             */
            public SignerConfig build() {
                return new SignerConfig(this);
            }
        }
    }

    /** Builder of {@link DefaultApkSignerEngine} instances. */
    public static class Builder {
        private List<SignerConfig> mSignerConfigs;
        private List<SignerConfig> mTargetedSignerConfigs;
        private SignerConfig mStampSignerConfig;
        private SigningCertificateLineage mSourceStampSigningCertificateLineage;
        private HybridSignerConfig mHybridSignerConfig;
        private boolean mSourceStampTimestampEnabled = true;
        private final int mMinSdkVersion;

        private boolean mV1SigningEnabled = true;
        private boolean mV2SigningEnabled = true;
        private boolean mV3SigningEnabled = true;
        private boolean mV4SigningEnabled;
        private int mRotationMinSdkVersion = V3SchemeConstants.DEFAULT_ROTATION_MIN_SDK_VERSION;
        private boolean mRotationTargetsDevRelease = false;
        private boolean mVerityEnabled = false;
        private boolean mDebuggableApkPermitted = true;
        private boolean mOtherSignersSignaturesPreserved;
        private String mCreatedBy = "1.0 (Android)";

        private SigningCertificateLineage mSigningCertificateLineage;

        // APK Signature Scheme v3 only supports a single signing certificate, so to move to v3
        // signing by default, but not require prior clients to update to explicitly disable v3
        // signing for multiple signers, we modify the mV3SigningEnabled depending on the provided
        // inputs (multiple signers and mSigningCertificateLineage in particular).  Maintain two
        // extra variables to record whether or not mV3SigningEnabled has been set directly by a
        // client and so should override the default behavior.
        private boolean mV3SigningExplicitlyDisabled = false;
        private boolean mV3SigningExplicitlyEnabled = false;

        /**
         * Constructs a new {@code Builder}.
         *
         * @param signerConfigs information about signers with which the APK will be signed. At
         *     least one signer configuration must be provided.
         * @param minSdkVersion API Level of the oldest Android platform on which the APK is
         *     supposed to be installed. See {@code minSdkVersion} attribute in the APK's {@code
         *     AndroidManifest.xml}. The higher the version, the stronger signing features will be
         *     enabled.
         */
        public Builder(List<SignerConfig> signerConfigs, int minSdkVersion) {
            if (signerConfigs.size() > 1) {
                // APK Signature Scheme v3 only supports single signer, unless a
                // SigningCertificateLineage is provided, in which case this will be reset to true,
                // since we don't yet have a v4 scheme about which to worry
                mV3SigningEnabled = false;
            }
            mSignerConfigs = new ArrayList<>(signerConfigs);
            mMinSdkVersion = minSdkVersion;
        }

        /**
         * Sets the APK signature schemes that should be enabled based on the options provided by
         * the caller.
         */
        private void setEnabledSignatureSchemes() {
            if (mV3SigningExplicitlyDisabled && mV3SigningExplicitlyEnabled) {
                throw new IllegalStateException(
                        "Builder configured to both enable and disable APK "
                                + "Signature Scheme v3 signing");
            }
            if (mV3SigningExplicitlyDisabled) {
                mV3SigningEnabled = false;
            } else if (mV3SigningExplicitlyEnabled) {
                mV3SigningEnabled = true;
            }
        }

        /**
         * Sets the SDK targeted signer configs based on the signing config and rotation options
         * provided by the caller.
         *
         * @throws InvalidKeyException if a {@link SigningCertificateLineage} cannot be created
         * from the provided options
         */
        private void setTargetedSignerConfigs() throws InvalidKeyException {
            mTargetedSignerConfigs = new ArrayList<>();
            if (mSignerConfigs.isEmpty()) {
                return;
            }
            SigningCertificateLineage mergedLineage = mergeSignerLineages(mSignerConfigs);

            // If no lineage was provided, either globally or with any targeted signers, then exit
            // early as there should only be a single signing identity (this could include multiple
            // signers for V1 or V2, but only a single signer is supported for V3+).
            if (mergedLineage == null) {
                processSignersWithoutLineage();
                return;
            }

            mSignerConfigs = getSortedSignerConfigs(mergedLineage);

            createTargetedSignerConfigs(mergedLineage);

            // Once all individual signer lineages are assigned, set the global lineage to the
            // merged lineage containing all signers to ensure that any lineage interactions during
            // signing will have all signers represented.
            mSigningCertificateLineage = mergedLineage;
        }

        /**
         * Validates the provided signer(s) when no signing lineage is present, ensuring that
         * multiple targeted signers are rejected, and migrating a single targeted signer if
         * applicable.
         */
        private void processSignersWithoutLineage() {
            boolean hasTargetedSigners = false;
            for (SignerConfig config : mSignerConfigs) {
                if (config.getMinSdkVersion() > 0) {
                    hasTargetedSigners = true;
                    break;
                }
            }

            if (hasTargetedSigners && mSignerConfigs.size() > 1) {
                throw new IllegalStateException(
                        "Multiple SDK-targeted signers were provided, but no lineage was found,"
                                + " targeted rotation requires a valid signing lineage.");
            }

            // If only one targeted signer was provided, then move it to the targeted list.
            if (mSignerConfigs.size() == 1 && hasTargetedSigners) {
                mTargetedSignerConfigs.add(mSignerConfigs.get(0));
                mSignerConfigs.clear();
            }
        }

        /**
         * Sorts and returns the signers by their effective SDK version, then relies on the merged
         * lineage to sort them. This guarantees that multiple configs sharing the same certificate
         * are grouped in increasing SDK version order.
         */
        private List<SignerConfig> getSortedSignerConfigs(SigningCertificateLineage mergedLineage) {
            // Sort using the effective SDK version, so that if a target SDK version was not
            // specified, the rotation minSdkVersion will be used instead.
            mSignerConfigs.sort(
                    (config1, config2) -> {
                        int effectiveMinSdk1 =
                                config1.getMinSdkVersion() == 0
                                        ? mRotationMinSdkVersion
                                        : config1.getMinSdkVersion();
                        int effectiveMinSdk2 =
                                config2.getMinSdkVersion() == 0
                                        ? mRotationMinSdkVersion
                                        : config2.getMinSdkVersion();
                        return Integer.compare(effectiveMinSdk1, effectiveMinSdk2);
                    });

            try {
                return mergedLineage.sortSignerConfigs(mSignerConfigs);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(
                        "Provided signer configs do not match the consolidated lineage", e);
            }
        }

        /**
         * Iterates through the signer configs, enforces SDK targeting constraints, populates the
         * targeted configs list, and leaves only the original signer in the base list.
         *
         * <p>Note, this method expects that the global signer configs will be sorted so that they
         * can be added to the targeted signer configs list in ascending order by SDK.
         */
        private void createTargetedSignerConfigs(SigningCertificateLineage lineage) {
            // Check if the first signer after sorting is the original signer or should
            // be used as a targeted config.
            SigningCertificateLineage subLineage =
                    lineage.getSubLineage(mSignerConfigs.get(0).getCertificates().get(0));
            int startIndex = 0;
            List<SignerConfig> originalSignerConfig = new ArrayList<>();
            if (subLineage.size() == 1) {
                startIndex = 1;
                originalSignerConfig.add(mSignerConfigs.get(0));
            }

            int previousMinSdkVersion = 0;
            boolean previousTargetsDevRelease = false;
            for (int i = startIndex; i < mSignerConfigs.size(); i++) {
                SignerConfig signerConfig = mSignerConfigs.get(i);
                int targetedMinSdkVersion =
                        signerConfig.getMinSdkVersion() == 0
                                ? mRotationMinSdkVersion
                                : signerConfig.getMinSdkVersion();

                // TODO(b/489178001): When the new per-signer targets development release option is
                // available, use that to flag the current signer in addition to this deprecated
                // option.
                boolean targetsDevRelease =
                        i == (mSignerConfigs.size() - 1) && mRotationTargetsDevRelease;

                if (targetedMinSdkVersion < previousMinSdkVersion) {
                    throw new IllegalStateException(
                            "Targeted SDK versions must increase alongside the signing lineage. "
                                    + "Signer "
                                    + signerConfig.getName()
                                    + "targets SDK "
                                    + targetedMinSdkVersion
                                    + ", but the previous signer targets "
                                    + previousMinSdkVersion);
                }

                // If the current and previous signers target the same release, this could either be
                // due to one signer targeting a development release, or else a build system is
                // providing all signers without explicit SDK targeting.
                if (targetedMinSdkVersion == previousMinSdkVersion) {
                    // If both the current and previous signers have the same value for targeting
                    // a development release and an explicit SDK version is being targeted, then
                    // report the failure since a developer should not have multiple explicit
                    // targeted signers targeting the same SDK version.
                    if (targetsDevRelease == previousTargetsDevRelease
                            && signerConfig.getMinSdkVersion() != 0) {
                        throw new IllegalStateException(
                                "Multiple SignerConfigs were found targeting SDK version "
                                        + targetedMinSdkVersion
                                        + ". The platform does not allow multiple active signers "
                                        + "for the same SDK version unless the newer signer "
                                        + "explicitly targets a development release.");
                    }
                }

                previousMinSdkVersion = targetedMinSdkVersion;
                previousTargetsDevRelease = targetsDevRelease;

                SignerConfig.Builder builder =
                        new SignerConfig.Builder(
                                signerConfig.getName(),
                                signerConfig.getKeyConfig(),
                                signerConfig.getCertificates(),
                                signerConfig.getDeterministicDsaSigning());
                SigningCertificateLineage targetedLineage =
                        signerConfig.getSigningCertificateLineage() != null
                                ? signerConfig.getSigningCertificateLineage()
                                : mSigningCertificateLineage;
                builder.setLineageForMinSdkVersion(targetedLineage, targetedMinSdkVersion);
                builder.setSignerTargetsDevRelease(targetsDevRelease);
                mTargetedSignerConfigs.add(builder.build());
            }
            mSignerConfigs = originalSignerConfig;
        }

        /**
         * Merges and returns the global {@link SigningCertificateLineage} provided through {@link
         * Builder#setSigningCertificateLineage(SigningCertificateLineage)} with any explicit
         * lineages set for each of the provided {@code signerConfigs}.
         */
        private SigningCertificateLineage mergeSignerLineages(List<SignerConfig> signerConfigs)
                throws InvalidKeyException {
            SigningCertificateLineage mergedLineage = mSigningCertificateLineage;

            for (SignerConfig config : signerConfigs) {
                SigningCertificateLineage lineage = config.getSigningCertificateLineage();
                if (lineage != null) {
                    if (mergedLineage == null) {
                        mergedLineage = lineage;
                    } else {
                        try {
                            mergedLineage = mergedLineage.mergeLineageWith(lineage);
                        } catch (IllegalArgumentException e) {
                            throw new IllegalStateException(
                                    "Signer "
                                            + config.getName()
                                            + " contains a lineage that "
                                            + "conflicts with other provided lineages.",
                                    e);
                        }
                    }
                }
            }
            return mergedLineage;
        }

        /**
         * Returns a new {@code DefaultApkSignerEngine} instance configured based on the
         * configuration of this builder.
         */
        public DefaultApkSignerEngine build() throws InvalidKeyException {
            if (mSignerConfigs.isEmpty() && mHybridSignerConfig == null) {
                throw new IllegalArgumentException("At least one signer config must be provided");
            }
            if (mSignerConfigs.isEmpty()
                    && mMinSdkVersion < V3SchemeConstants.MIN_SDK_WITH_V32_SUPPORT) {
                throw new IllegalArgumentException(
                        "Signing with only a hybrid signer config requires a minimum SDK version"
                                + " of at least "
                                + V3SchemeConstants.MIN_SDK_WITH_V32_SUPPORT);
            }
            setEnabledSignatureSchemes();
            setTargetedSignerConfigs();

            // make sure our signers are appropriately setup
            if (mSigningCertificateLineage != null) {
                if (!mV3SigningEnabled && mSignerConfigs.size() > 1) {
                    // this is a strange situation: we've provided a valid rotation history, but
                    // are only signing with v1/v2.  blow up, since we don't know for sure with
                    // which signer the user intended to sign
                    throw new IllegalStateException(
                            "Provided multiple signers which are part of the"
                                    + " SigningCertificateLineage, but not signing with APK"
                                    + " Signature Scheme v3");
                }
            } else if (mV3SigningEnabled && mSignerConfigs.size() > 1) {
                throw new IllegalStateException(
                        "Multiple signing certificates provided for use with APK Signature Scheme"
                                + " v3 without an accompanying SigningCertificateLineage");
            }

            return new DefaultApkSignerEngine(
                    mSignerConfigs,
                    mTargetedSignerConfigs,
                    mStampSignerConfig,
                    mSourceStampSigningCertificateLineage,
                    mSourceStampTimestampEnabled,
                    mHybridSignerConfig,
                    mMinSdkVersion,
                    mV1SigningEnabled,
                    mV2SigningEnabled,
                    mV3SigningEnabled,
                    mV4SigningEnabled,
                    mVerityEnabled,
                    mDebuggableApkPermitted,
                    mOtherSignersSignaturesPreserved,
                    mCreatedBy,
                    mSigningCertificateLineage);
        }

        /** Sets the signer configuration for the SourceStamp to be embedded in the APK. */
        public Builder setStampSignerConfig(SignerConfig stampSignerConfig) {
            mStampSignerConfig = stampSignerConfig;
            return this;
        }

        /**
         * Sets the source stamp {@link SigningCertificateLineage}. This structure provides proof of
         * signing certificate rotation for certificates previously used to sign source stamps.
         */
        public Builder setSourceStampSigningCertificateLineage(
                SigningCertificateLineage sourceStampSigningCertificateLineage) {
            mSourceStampSigningCertificateLineage = sourceStampSigningCertificateLineage;
            return this;
        }

        /**
         * Sets whether the source stamp should contain the timestamp attribute with the time
         * at which the source stamp was signed.
         */
        public Builder setSourceStampTimestampEnabled(boolean value) {
            mSourceStampTimestampEnabled = value;
            return this;
        }

        /** Sets the signing configuration of the hybrid signer to be embedded in th APK. */
        public Builder setHybridSignerConfig(HybridSignerConfig hybridSignerConfig) {
            mHybridSignerConfig = hybridSignerConfig;
            return this;
        }

        /**
         * Sets whether the APK should be signed using JAR signing (aka v1 signature scheme).
         *
         * <p>By default, the APK will be signed using this scheme.
         */
        public Builder setV1SigningEnabled(boolean enabled) {
            mV1SigningEnabled = enabled;
            return this;
        }

        /**
         * Sets whether the APK should be signed using APK Signature Scheme v2 (aka v2 signature
         * scheme).
         *
         * <p>By default, the APK will be signed using this scheme.
         */
        public Builder setV2SigningEnabled(boolean enabled) {
            mV2SigningEnabled = enabled;
            return this;
        }

        /**
         * Sets whether the APK should be signed using APK Signature Scheme v3 (aka v3 signature
         * scheme).
         *
         * <p>By default, the APK will be signed using this scheme.
         */
        public Builder setV3SigningEnabled(boolean enabled) {
            mV3SigningEnabled = enabled;
            if (enabled) {
                mV3SigningExplicitlyEnabled = true;
            } else {
                mV3SigningExplicitlyDisabled = true;
            }
            return this;
        }

        /**
         * Sets whether the APK should be signed using the verity signature algorithm in the v2 and
         * v3 signature blocks.
         *
         * <p>By default, the APK will be signed using the verity signature algorithm for the v2 and
         * v3 signature schemes.
         */
        public Builder setVerityEnabled(boolean enabled) {
            mVerityEnabled = enabled;
            return this;
        }

        /**
         * Sets whether {@link #signV4} will be called on the output APK. If so, the APK Signature
         * Scheme v4 Merkle tree leaves of the APK contents before the APK Signing Block are
         * computed in the same pass as the APK Signature Scheme v2 digests, rather than by
         * reading the contents again in {@link #signV4}.
         *
         * <p>By default, this is disabled.
         */
        public Builder setV4SigningEnabled(boolean enabled) {
            mV4SigningEnabled = enabled;
            return this;
        }

        /**
         * Sets whether the APK should be signed even if it is marked as debuggable ({@code
         * android:debuggable="true"} in its {@code AndroidManifest.xml}). For backward
         * compatibility reasons, the default value of this setting is {@code true}.
         *
         * <p>It is dangerous to sign debuggable APKs with production/release keys because Android
         * platform loosens security checks for such APKs. For example, arbitrary unauthorized code
         * may be executed in the context of such an app by anybody with ADB shell access.
         */
        public Builder setDebuggableApkPermitted(boolean permitted) {
            mDebuggableApkPermitted = permitted;
            return this;
        }

        /**
         * Sets whether signatures produced by signers other than the ones configured in this engine
         * should be copied from the input APK to the output APK.
         *
         * <p>By default, signatures of other signers are omitted from the output APK.
         */
        public Builder setOtherSignersSignaturesPreserved(boolean preserved) {
            mOtherSignersSignaturesPreserved = preserved;
            return this;
        }

        /** Sets the value of the {@code Created-By} field in JAR signature files. */
        public Builder setCreatedBy(String createdBy) {
            if (createdBy == null) {
                throw new NullPointerException();
            }
            mCreatedBy = createdBy;
            return this;
        }

        /**
         * Sets the {@link SigningCertificateLineage} to use with the v3 signature scheme. This
         * structure provides proof of signing certificate rotation linking {@link SignerConfig}
         * objects to previous ones.
         */
        public Builder setSigningCertificateLineage(
                SigningCertificateLineage signingCertificateLineage) {
            if (signingCertificateLineage != null) {
                mV3SigningEnabled = true;
                mSigningCertificateLineage = signingCertificateLineage;
            }
            return this;
        }

        /**
         * Sets the minimum Android platform version (API Level) for which an APK's rotated signing
         * key should be used to produce the APK's signature. The original signing key for the APK
         * will be used for all previous platform versions. If a rotated key with signing lineage is
         * not provided then this method is a noop.
         *
         * <p>By default, if a signing lineage is specified with {@link
         * #setSigningCertificateLineage(SigningCertificateLineage)}, then the APK Signature Scheme
         * V3.1 will be used to only apply the rotation on devices running Android T+.
         *
         * <p><em>Note:</em>Specifying a {@code minSdkVersion} value <= 32 (Android Sv2) will result
         * in the original V3 signing block being used without platform targeting.
         */
        public Builder setMinSdkVersionForRotation(int minSdkVersion) {
            // If the provided SDK version does not support v3.1, then use the default SDK version
            // with rotation support.
            if (minSdkVersion < MIN_SDK_WITH_V31_SUPPORT) {
                mRotationMinSdkVersion = MIN_SDK_WITH_V3_SUPPORT;
            } else {
                mRotationMinSdkVersion = minSdkVersion;
            }
            return this;
        }

        /**
         * Sets whether the rotation-min-sdk-version is intended to target a development release;
         * this is primarily required after the T SDK is finalized, and an APK needs to target U
         * during its development cycle for rotation.
         *
         * <p>This is only required after the T SDK is finalized since S and earlier releases do
         * not know about the V3.1 block ID, but once T is released and work begins on U, U will
         * use the SDK version of T during development. Specifying a rotation-min-sdk-version of T's
         * SDK version along with setting {@code enabled} to true will allow an APK to use the
         * rotated key on a device running U while causing this to be bypassed for T.
         *
         * <p><em>Note:</em>If the rotation-min-sdk-version is less than or equal to 32 (Android
         * Sv2), then the rotated signing key will be used in the v3.0 signing block and this call
         * will be a noop.
         */
        public Builder setRotationTargetsDevRelease(boolean enabled) {
            mRotationTargetsDevRelease = enabled;
            return this;
        }
    }
}
