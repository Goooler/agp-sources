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

package com.android.apksig.internal.apk.v4;

import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V3;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V31;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V32;
import static com.android.apksig.internal.apk.ApkSigningBlockUtils.encodeCertificates;
import static com.android.apksig.internal.apk.v2.V2SchemeConstants.APK_SIGNATURE_SCHEME_V2_BLOCK_ID;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.APK_SIGNATURE_SCHEME_V32_BLOCK_ID;
import static com.android.apksig.internal.apk.v3.V3SchemeConstants.APK_SIGNATURE_SCHEME_V3_BLOCK_ID;

import com.android.apksig.apk.ApkUtils;
import com.android.apksig.internal.apk.ApkSigningBlockUtils;
import com.android.apksig.internal.apk.ContentDigestAlgorithm;
import com.android.apksig.internal.apk.SignatureAlgorithm;
import com.android.apksig.internal.apk.SignatureInfo;
import com.android.apksig.internal.apk.v2.V2SchemeVerifier;
import com.android.apksig.internal.apk.v3.V3SchemeSigner;
import com.android.apksig.internal.apk.v3.V3SchemeVerifier;
import com.android.apksig.internal.util.AndroidSdkVersion;
import com.android.apksig.internal.util.Pair;
import com.android.apksig.util.DataSource;
import com.android.apksig.util.RunnablesExecutor;
import com.android.apksig.zip.ZipFormatException;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.SignatureException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * APK Signature Scheme V4 signer. V4 scheme file contains 2 mandatory fields - used during
 * installation. And optional verity tree - has to be present during session commit.
 * <p>
 * The fields:
 * <p>
 * 1. hashingInfo - verity root hash and hashing info,
 * 2. signingInfo - certificate, public key and signature,
 * For more details see V4Signature.
 * </p>
 * (optional) verityTree: integer size prepended bytes of the verity hash tree.
 * <p>
 */
public abstract class V4SchemeSigner {
    /**
     * Hidden constructor to prevent instantiation.
     */
    private V4SchemeSigner() {
    }

    /**
     * Configuration for a single post-tree V4.2 extension entry.
     */
    public static final class ExtensionEntryConfig {
        public final int blockId;
        public final int minSdkVersion;
        public final int maxSdkVersion;

        /**
         * The 32-bit entry selection flags bitmask (see {@link
         * V4ExtensionRegion#ENTRY_FLAG_TARGETS_DEV_RELEASE}); reserved bits must be {@code 0}.
         */
        public final int flags;

        public final List<ApkSigningBlockUtils.SignerConfig> signers;

        /**
         * Constructs an extension entry configuration with {@code flags == 0}.
         *
         * @param blockId the APK Signing Block ID targeted by the entry
         * @param minSdkVersion the minimum Android SDK version (inclusive) targeted by the entry
         * @param maxSdkVersion the maximum Android SDK version (inclusive) targeted by the entry
         * @param signers the list of signers to include in the entry, or {@code null} for an empty
         *     list
         */
        public ExtensionEntryConfig(
                int blockId,
                int minSdkVersion,
                int maxSdkVersion,
                List<ApkSigningBlockUtils.SignerConfig> signers) {
            this(blockId, minSdkVersion, maxSdkVersion, /* flags= */ 0, signers);
        }

        /**
         * Constructs an extension entry configuration with explicit selection flags.
         *
         * @param blockId the APK Signing Block ID targeted by the entry
         * @param minSdkVersion the minimum Android SDK version (inclusive) targeted by the entry
         * @param maxSdkVersion the maximum Android SDK version (inclusive) targeted by the entry
         * @param flags the entry selection flags bitmask (see {@link
         *     V4ExtensionRegion#ENTRY_FLAG_TARGETS_DEV_RELEASE})
         * @param signers the list of signers to include in the entry, or {@code null} for an empty
         *     list
         * @throws IllegalArgumentException if {@code flags} sets any bit other than {@code
         *     V4ExtensionRegion.ENTRY_FLAG_TARGETS_DEV_RELEASE}
         */
        public ExtensionEntryConfig(
                int blockId,
                int minSdkVersion,
                int maxSdkVersion,
                int flags,
                List<ApkSigningBlockUtils.SignerConfig> signers) {
            if ((flags & ~V4ExtensionRegion.ENTRY_FLAG_TARGETS_DEV_RELEASE) != 0) {
                throw new IllegalArgumentException(
                        "Unsupported V4.2 extension entry flags: 0x"
                                + Integer.toHexString(flags)
                                + " (reserved bits must be 0)");
            }
            this.blockId = blockId;
            this.minSdkVersion = minSdkVersion;
            this.maxSdkVersion = maxSdkVersion;
            this.flags = flags;
            this.signers =
                    signers != null
                            ? Collections.unmodifiableList(new ArrayList<>(signers))
                            : Collections.emptyList();
        }
    }

    public static class SignerConfig {
        final public ApkSigningBlockUtils.SignerConfig v4Config;
        final public ApkSigningBlockUtils.SignerConfig v41Config;
        final public List<ExtensionEntryConfig> extensionEntries;

        public SignerConfig(List<ApkSigningBlockUtils.SignerConfig> v4Configs,
                List<ApkSigningBlockUtils.SignerConfig> v41Configs) throws InvalidKeyException {
            this(v4Configs, v41Configs, Collections.emptyList());
        }

        public SignerConfig(
                List<ApkSigningBlockUtils.SignerConfig> v4Configs,
                List<ApkSigningBlockUtils.SignerConfig> v41Configs,
                List<ExtensionEntryConfig> extensionEntries)
                throws InvalidKeyException {
            List<ExtensionEntryConfig> extList =
                    extensionEntries != null
                            ? Collections.unmodifiableList(new ArrayList<>(extensionEntries))
                            : Collections.emptyList();
            if (v4Configs == null || v4Configs.isEmpty()) {
                if (extList.isEmpty()) {
                    throw new InvalidKeyException(
                            "Only accepting one signer config for V4 Signature.");
                }
                this.v4Config = null;
            } else if (v4Configs.size() != 1) {
                throw new InvalidKeyException("Only accepting one signer config for V4 Signature.");
            } else {
                this.v4Config = v4Configs.get(0);
            }
            if (v41Configs != null && !v41Configs.isEmpty()) {
                if (this.v4Config == null) {
                    throw new InvalidKeyException(
                            "Placeholder default V4 signer cannot be combined with V4.1 signing"
                                    + " info blocks.");
                }
                if (v41Configs.size() != 1) {
                    throw new InvalidKeyException(
                            "Only accepting one signer config for V4.1 Signature.");
                }
                this.v41Config = v41Configs.get(0);
            } else {
                this.v41Config = null;
            }
            for (int i = 0; i < extList.size(); i++) {
                ExtensionEntryConfig a = extList.get(i);
                if (a.minSdkVersion > a.maxSdkVersion) {
                    throw new InvalidKeyException(
                            "Invalid SDK range ["
                                    + a.minSdkVersion
                                    + ", "
                                    + a.maxSdkVersion
                                    + "] for extension entry blockId 0x"
                                    + Integer.toHexString(a.blockId));
                }
                if (a.signers.isEmpty()) {
                    throw new InvalidKeyException(
                            "Extension entry for blockId 0x"
                                    + Integer.toHexString(a.blockId)
                                    + " must contain at least one signer.");
                }
                for (int j = i + 1; j < extList.size(); j++) {
                    ExtensionEntryConfig b = extList.get(j);
                    if (a.blockId == b.blockId
                            && a.minSdkVersion <= b.maxSdkVersion
                            && b.minSdkVersion <= a.maxSdkVersion) {
                        throw new InvalidKeyException(
                                "Overlapping SDK ranges for extension entry blockId 0x"
                                        + Integer.toHexString(a.blockId));
                    }
                }
            }
            this.extensionEntries = extList;
        }
    }

    /**
     * Based on a public key, return a signing algorithm that supports verity.
     */
    public static List<SignatureAlgorithm> getSuggestedSignatureAlgorithms(PublicKey signingKey,
            int minSdkVersion, boolean apkSigningBlockPaddingSupported,
            boolean deterministicDsaSigning)
            throws InvalidKeyException {
        List<SignatureAlgorithm> algorithms = V3SchemeSigner.getSuggestedSignatureAlgorithms(
                signingKey, minSdkVersion,
                apkSigningBlockPaddingSupported, deterministicDsaSigning);
        // Keeping only supported algorithms.
        for (Iterator<SignatureAlgorithm> iter = algorithms.listIterator(); iter.hasNext(); ) {
            final SignatureAlgorithm algorithm = iter.next();
            if (!isSupported(algorithm.getContentDigestAlgorithm(), false)) {
                iter.remove();
            }
        }
        return algorithms;
    }

    /**
     * Compute hash tree and generate v4 signature for a given APK. Write the serialized data to
     * output file.
     *
     * @param precomputedLeafHashes leaves of the hash tree for a prefix of {@code apkContent}, or
     *     {@code null}. See {@link ApkSigningBlockUtils#computeChunkVerityTreeAndDigest}.
     */
    public static void generateV4Signature(
        RunnablesExecutor executor, DataSource apkContent, SignerConfig signerConfig,
        File outputFile, byte[] precomputedLeafHashes)
        throws IOException, InvalidKeyException, NoSuchAlgorithmException {
      Pair<V4Signature, byte[]> pair =
          generateV4Signature(executor, apkContent, signerConfig, precomputedLeafHashes);
      try (final OutputStream output = new FileOutputStream(outputFile)) {
        V4Signature sig = pair.getFirst();
        sig.writeTo(output);
        V4Signature.writeBytes(output, pair.getSecond());
        if (sig.extensionRegion != null && sig.extensionRegion.length > 0) {
          output.write(sig.extensionRegion);
        }
      } catch (IOException e) {
        outputFile.delete();
        throw e;
      }
    }

    /**
     * Writes a tree-elided {@code .idsig} stream ({@code version || hashing_info || signing_infos
     * || uint32(0) || extension_region}) to {@code out}, using {@code sig.extensionRegion} if
     * present.
     *
     * <p>The 4-byte {@code verity_tree} length {@code uint32(0)} is always written even when
     * {@code sig.extensionRegion} is {@code null} or empty (in which case no extension region bytes
     * are appended). This produces the tree-elided {@code .idsig} form defined by APK Signature
     * Scheme v4.2, not the legacy header-only {@code .idsig} used by pre-V4.2 FSI deliveries;
     * callers that need a legacy header-only file must use
     * {@link V4Signature#writeTo(OutputStream)} instead.
     *
     * <p>Note that pre-V4.2 {@code apksig} releases treat {@code uint32(0)} as a 0-byte tree and
     * fail tree verification ({@code V4_SIG_APK_TREE_DID_NOT_VERIFY}), whereas the Android
     * platform reads only the legacy header and is unaffected.
     *
     * @param sig the V4 signature header (and optional {@code extensionRegion}) to write
     * @param out destination stream
     * @throws IOException if an I/O error occurs while writing to {@code out}
     */
    public static void writeTreeElided(V4Signature sig, OutputStream out) throws IOException {
        writeTreeElided(sig, sig.extensionRegion, out);
    }

    /**
     * Writes a tree-elided {@code .idsig} stream ({@code version || hashing_info || signing_infos
     * || uint32(0) || extension_region}) to {@code out} using the explicitly supplied
     * {@code extensionRegion}.
     *
     * <p>This method always writes the 4-byte {@code verity_tree} length {@code uint32(0)}, even
     * when {@code extensionRegion} is {@code null} or empty (in which case no extension region
     * bytes are appended, regardless of {@code sig.extensionRegion}; use
     * {@link #writeTreeElided(V4Signature, OutputStream)} to serialize {@code sig.extensionRegion}
     * directly). This produces the tree-elided {@code .idsig} form defined by APK Signature Scheme
     * v4.2, not the legacy header-only {@code .idsig} used by pre-V4.2 FSI deliveries; callers that
     * need a legacy header-only file must use {@link V4Signature#writeTo(OutputStream)} instead.
     *
     * <p>Note that pre-V4.2 {@code apksig} releases treat {@code uint32(0)} as a 0-byte tree and
     * fail tree verification ({@code V4_SIG_APK_TREE_DID_NOT_VERIFY}), whereas the Android
     * platform reads only the legacy header and is unaffected.
     *
     * @param sig the V4 signature header to write
     * @param extensionRegion explicit serialized V4.2 extension region bytes to write, or
     *     {@code null}/empty to omit the extension region
     * @param out destination stream
     * @throws IOException if an I/O error occurs while writing to {@code out}
     */
    public static void writeTreeElided(
            V4Signature sig, byte[] extensionRegion, OutputStream out) throws IOException {
        sig.writeTo(out);
        V4Signature.writeIntLE(out, 0);
        if (extensionRegion != null && extensionRegion.length > 0) {
            out.write(extensionRegion);
        }
    }

    /**
     * Generate v4 signature and hash tree for a given APK.
     *
     * @param precomputedLeafHashes leaves of the hash tree for a prefix of {@code apkContent}, or
     *     {@code null}. See {@link ApkSigningBlockUtils#computeChunkVerityTreeAndDigest}.
     */
    public static Pair<V4Signature, byte[]> generateV4Signature(
            RunnablesExecutor executor,
            DataSource apkContent,
            SignerConfig signerConfig,
            byte[] precomputedLeafHashes)
            throws IOException, InvalidKeyException, NoSuchAlgorithmException {
        // Salt has to stay empty for fs-verity compatibility.
        final byte[] salt = null;
        // Not used by apksigner.
        final byte[] additionalData = null;

        final long fileSize = apkContent.size();

        boolean needsClassicalApkDigests =
                signerConfig.v4Config != null || signerConfig.v41Config != null;
        for (ExtensionEntryConfig entryConfig : signerConfig.extensionEntries) {
            if (entryConfig.blockId == APK_SIGNATURE_SCHEME_V31_BLOCK_ID) {
                needsClassicalApkDigests = true;
            }
        }

        // Obtaining the strongest supported digest for each of the v2/v3/v3.1 blocks
        // (CHUNKED_SHA256 or CHUNKED_SHA512) when legacy/V4.1 signers are configured.
        List<V3SignerDigest> v31SignerDigests = new ArrayList<>();
        final Map<Integer, byte[]> apkDigests =
                needsClassicalApkDigests
                        ? getApkDigests(apkContent, v31SignerDigests)
                        : Collections.emptyMap();

        HybridDigests hybridDigests = null;
        for (ExtensionEntryConfig entryConfig : signerConfig.extensionEntries) {
            if (entryConfig.blockId == APK_SIGNATURE_SCHEME_V32_BLOCK_ID) {
                try {
                    ApkUtils.ZipSections zipSections = ApkUtils.findZipSections(apkContent);
                    hybridDigests = getV32SignerDigests(apkContent, zipSections);
                } catch (ZipFormatException e) {
                    throw new IOException("Malformed APK: not a ZIP archive", e);
                } catch (SignatureException e) {
                    throw new InvalidKeyException("Failed to extract V3.2 signer digests", e);
                }
                break;
            }
        }

        // Obtaining the merkle tree and the root hash in verity format.
        ApkSigningBlockUtils.VerityTreeAndDigest verityContentDigestInfo =
                ApkSigningBlockUtils.computeChunkVerityTreeAndDigest(
                        executor, apkContent, precomputedLeafHashes);

        final ContentDigestAlgorithm verityContentDigestAlgorithm =
                verityContentDigestInfo.contentDigestAlgorithm;
        final byte[] rootHash = verityContentDigestInfo.rootHash;
        final byte[] tree = verityContentDigestInfo.tree;

        final Pair<Integer, Byte> hashingAlgorithmBlockSizePair = convertToV4HashingInfo(
                verityContentDigestAlgorithm);
        final V4Signature.HashingInfo hashingInfo = new V4Signature.HashingInfo(
                hashingAlgorithmBlockSizePair.getFirst(), hashingAlgorithmBlockSizePair.getSecond(),
                salt, rootHash);

        // Generating SigningInfo and combining everything into V4Signature.
        final V4Signature signature;
        try {
            signature =
                    generateSignature(
                            signerConfig,
                            hashingInfo,
                            apkDigests,
                            v31SignerDigests,
                            hybridDigests,
                            additionalData,
                            fileSize);
        } catch (InvalidKeyException | SignatureException | CertificateEncodingException e) {
            throw new InvalidKeyException("Signer failed", e);
        }

        return Pair.of(signature, tree);
    }

    private static V4Signature.SigningInfo generateSigningInfo(
            ApkSigningBlockUtils.SignerConfig signerConfig,
            V4Signature.HashingInfo hashingInfo,
            byte[] apkDigest, byte[] additionalData, long fileSize)
            throws NoSuchAlgorithmException, InvalidKeyException, SignatureException,
            CertificateEncodingException {
        if (signerConfig.certificates.isEmpty()) {
            throw new SignatureException("No certificates configured for signer");
        }

        // Collecting data for signing.
        final PublicKey publicKey = signerConfig.certificates.get(0).getPublicKey();

        final List<byte[]> encodedCertificates = encodeCertificates(signerConfig.certificates);
        final byte[] encodedCertificate = encodedCertificates.get(0);

        final V4Signature.SigningInfo signingInfoNoSignature = new V4Signature.SigningInfo(apkDigest,
                encodedCertificate, additionalData, publicKey.getEncoded(), -1, null);

        final byte[] data = V4Signature.getSignedData(fileSize, hashingInfo,
                signingInfoNoSignature);

        // Signing.
        final List<Pair<Integer, byte[]>> signatures =
                ApkSigningBlockUtils.generateSignaturesOverData(signerConfig, data);
        if (signatures.size() != 1) {
            throw new SignatureException("Should only be one signature generated");
        }

        final int signatureAlgorithmId = signatures.get(0).getFirst();
        final byte[] signature = signatures.get(0).getSecond();

        return new V4Signature.SigningInfo(apkDigest,
                encodedCertificate, additionalData, publicKey.getEncoded(), signatureAlgorithmId,
                signature);
    }

    private static V4Signature.SigningInfo generateExtensionSigningInfo(
            ApkSigningBlockUtils.SignerConfig signerConfig,
            V4Signature.HashingInfo hashingInfo,
            byte[] apkDigest,
            byte[] entryPrefix,
            long fileSize)
            throws NoSuchAlgorithmException, InvalidKeyException, SignatureException,
                    CertificateEncodingException {
        if (signerConfig.certificates.isEmpty()) {
            throw new SignatureException("No certificates configured for signer");
        }

        final PublicKey publicKey = signerConfig.certificates.get(0).getPublicKey();
        final List<byte[]> encodedCertificates = encodeCertificates(signerConfig.certificates);
        final byte[] encodedCertificate = encodedCertificates.get(0);
        final byte[] emptyAdditionalData = new byte[0];

        final V4Signature.SigningInfo signingInfoNoSignature =
                new V4Signature.SigningInfo(
                        apkDigest,
                        encodedCertificate,
                        emptyAdditionalData,
                        publicKey.getEncoded(),
                        -1,
                        null);

        final byte[] data =
                V4Signature.getSignedDataV42(
                        fileSize, hashingInfo, signingInfoNoSignature, entryPrefix);

        final List<Pair<Integer, byte[]>> signatures =
                ApkSigningBlockUtils.generateSignaturesOverData(signerConfig, data);
        if (signatures.size() != 1) {
            throw new SignatureException("Should only be one signature generated");
        }

        final int signatureAlgorithmId = signatures.get(0).getFirst();
        final byte[] signature = signatures.get(0).getSecond();

        return new V4Signature.SigningInfo(
                apkDigest,
                encodedCertificate,
                emptyAdditionalData,
                publicKey.getEncoded(),
                signatureAlgorithmId,
                signature);
    }

    private static V4Signature generateSignature(
            SignerConfig signerConfig,
            V4Signature.HashingInfo hashingInfo,
            Map<Integer, byte[]> apkDigests,
            List<V3SignerDigest> v31SignerDigests,
            HybridDigests hybridDigests,
            byte[] additionalData,
            long fileSize)
            throws NoSuchAlgorithmException, InvalidKeyException, SignatureException,
            CertificateEncodingException {
        final V4Signature.SigningInfo signingInfo;
        if (signerConfig.v4Config != null) {
            byte[] apkDigest = apkDigests.containsKey(VERSION_APK_SIGNATURE_SCHEME_V3)
                    ? apkDigests.get(VERSION_APK_SIGNATURE_SCHEME_V3)
                    : apkDigests.get(VERSION_APK_SIGNATURE_SCHEME_V2);
            if (apkDigest == null) {
                throw new SignatureException(
                        "V4 cannot be signed without a V2 or V3.0 content digest");
            }
            signingInfo = generateSigningInfo(signerConfig.v4Config,
                    hashingInfo, apkDigest, additionalData, fileSize);
        } else {
            signingInfo = V4Signature.SigningInfo.placeholder();
        }

        final V4Signature.SigningInfos signingInfos;
        if (signerConfig.v41Config != null) {
            if (v31SignerDigests.isEmpty()) {
                throw new SignatureException(
                        "V4.1 cannot be signed without a V3.1 content digest");
            }
            byte[] apkDigest =
                    selectV31Digest(
                            signerConfig.v41Config,
                            signerConfig.v41Config.minSdkVersion,
                            signerConfig.v41Config.maxSdkVersion,
                            signerConfig.v41Config.signerTargetsDevRelease,
                            v31SignerDigests);
            final V4Signature.SigningInfoBlock extSigningBlock = new V4Signature.SigningInfoBlock(
                    APK_SIGNATURE_SCHEME_V31_BLOCK_ID,
                    generateSigningInfo(signerConfig.v41Config, hashingInfo, apkDigest,
                            additionalData, fileSize).toByteArray());
            signingInfos = new V4Signature.SigningInfos(signingInfo, extSigningBlock);
        } else {
            signingInfos = new V4Signature.SigningInfos(signingInfo);
        }

        byte[] extensionRegionBytes = null;
        if (!signerConfig.extensionEntries.isEmpty()) {
            List<V4ExtensionRegion.EntryV1> entries =
                    new ArrayList<>(signerConfig.extensionEntries.size());
            for (ExtensionEntryConfig entryConfig : signerConfig.extensionEntries) {
                byte[] entryPrefix =
                        V4ExtensionRegion.buildV1PrefixBytes(
                                entryConfig.blockId,
                                entryConfig.minSdkVersion,
                                entryConfig.maxSdkVersion,
                                entryConfig.flags,
                                entryConfig.signers.size());
                List<V4Signature.SigningInfo> entrySigningInfos =
                        new ArrayList<>(entryConfig.signers.size());
                for (ApkSigningBlockUtils.SignerConfig sc : entryConfig.signers) {
                    if (sc.certificates.isEmpty()) {
                        throw new SignatureException("No certificates configured for signer");
                    }
                    byte[] signerApkDigest;
                    if (entryConfig.blockId == APK_SIGNATURE_SCHEME_V32_BLOCK_ID) {
                        if (hybridDigests == null) {
                            throw new SignatureException(
                                    "V4.2 V3.2 extension entry requires V3.2 signer digests");
                        }
                        signerApkDigest =
                                hybridDigests.getDigestForCertificate(sc.certificates.get(0));
                        if (signerApkDigest == null) {
                            throw new InvalidKeyException(
                                    "V4.2 V3.2 extension entry signer certificate does not match"
                                            + " any V3.2 signer in the APK");
                        }
                    } else if (entryConfig.blockId == APK_SIGNATURE_SCHEME_V31_BLOCK_ID) {
                        if (v31SignerDigests.isEmpty()) {
                            throw new SignatureException(
                                    "V4.2 V3.1 extension entry requires a V3.1 content digest");
                        }
                        signerApkDigest =
                                selectV31Digest(
                                        sc,
                                        entryConfig.minSdkVersion,
                                        entryConfig.maxSdkVersion,
                                        (entryConfig.flags
                                                        & V4ExtensionRegion
                                                                .ENTRY_FLAG_TARGETS_DEV_RELEASE)
                                                != 0,
                                        v31SignerDigests);
                    } else {
                        throw new InvalidKeyException(
                                "Unsupported extension entry blockId: 0x"
                                        + Integer.toHexString(entryConfig.blockId));
                    }
                    entrySigningInfos.add(
                            generateExtensionSigningInfo(
                                    sc, hashingInfo, signerApkDigest, entryPrefix, fileSize));
                }
                entries.add(
                        new V4ExtensionRegion.EntryV1(
                                entryConfig.blockId,
                                entryConfig.minSdkVersion,
                                entryConfig.maxSdkVersion,
                                entryConfig.flags,
                                entrySigningInfos));
            }
            try {
                extensionRegionBytes = V4ExtensionRegion.serialize(entries);
            } catch (IllegalArgumentException e) {
                throw new InvalidKeyException("Failed to serialize V4.2 extension region", e);
            }
        }

        return new V4Signature(
                V4Signature.CURRENT_VERSION,
                hashingInfo.toByteArray(),
                signingInfos.toByteArray(),
                extensionRegionBytes);
    }

    private static byte[] selectV31Digest(
            ApkSigningBlockUtils.SignerConfig signerConfig,
            int minSdkVersion,
            int maxSdkVersion,
            boolean targetsDevRelease,
            List<V3SignerDigest> v31SignerDigests)
            throws CertificateEncodingException, InvalidKeyException {
        if (v31SignerDigests == null || v31SignerDigests.isEmpty()) {
            throw new InvalidKeyException("No V3.1 signer digests available");
        }
        if (signerConfig.certificates.isEmpty()) {
            throw new InvalidKeyException("No certificates configured for V3.1 signer");
        }
        byte[] targetCert = signerConfig.certificates.get(0).getEncoded();
        List<V3SignerDigest> matches = new ArrayList<>();
        for (V3SignerDigest d : v31SignerDigests) {
            // Direct V4SchemeSigner.SignerConfig callers may leave minSdkVersion unset (<= 0) on
            // v41Config; in that case match by certificate and fail closed below if ambiguous.
            boolean rangeMatches =
                    (minSdkVersion <= 0)
                            || (d.minSdkVersion <= maxSdkVersion
                                    && minSdkVersion <= d.maxSdkVersion);
            if (rangeMatches && Arrays.equals(d.encodedCert, targetCert)) {
                matches.add(d);
            }
        }
        if (matches.size() == 1) {
            return matches.get(0).digest;
        }
        if (matches.size() > 1 && minSdkVersion > 0) {
            V3SignerDigest devFiltered = null;
            for (V3SignerDigest d : matches) {
                if (d.targetsDevRelease == targetsDevRelease) {
                    if (devFiltered != null) {
                        devFiltered = null;
                        break;
                    }
                    devFiltered = d;
                }
            }
            if (devFiltered != null) {
                return devFiltered.digest;
            }
        }
        if (matches.size() > 1) {
            throw new InvalidKeyException(
                    "V4 V3.1 signer configuration ["
                            + minSdkVersion
                            + ", "
                            + maxSdkVersion
                            + "] ambiguously matches multiple V3.1 signers in the APK");
        }
        throw new InvalidKeyException(
                "V4 V3.1 signer configuration does not match any V3.1 signer in the APK");
    }

    /**
     * Returns a {@code Map} from the APK signature scheme version to a {@code byte[]} of the
     * strongest supported content digest found in that version's signature block for the V2 and
     * V3.0 signatures in the provided {@code apk}, and populates {@code outV31SignerDigests} with
     * the per-signer V3.1 digests when a V3.1 block is present.
     *
     * <p>If a supported content digest algorithm is not found in any of the signature blocks,
     * or if the APK is not signed by any of these signature schemes, then an {@code IOException}
     * is thrown.
     */
    private static Map<Integer, byte[]> getApkDigests(
            DataSource apk, List<V3SignerDigest> outV31SignerDigests)
            throws IOException, InvalidKeyException {
        ApkUtils.ZipSections zipSections;
        try {
            zipSections = ApkUtils.findZipSections(apk);
        } catch (ZipFormatException e) {
            throw new IOException("Malformed APK: not a ZIP archive", e);
        }

        Map<Integer, byte[]> sigSchemeToDigest = new HashMap<>(1);
        try {
            List<V3SignerDigest> v31Digests = getV31SignerDigests(apk, zipSections);
            if (outV31SignerDigests != null) {
                outV31SignerDigests.addAll(v31Digests);
            }
        } catch (SignatureException e) {
            if (!(e.getCause() instanceof ApkSigningBlockUtils.SignatureNotFoundException)) {
                String msg =
                        e.getMessage() != null
                                ? "Failed to extract V3.1 signer digests: " + e.getMessage()
                                : "Failed to extract V3.1 signer digests";
                throw new InvalidKeyException(msg, e);
            }
            // It is expected to catch a SignatureNotFoundException if the APK does not have a v3.1
            // signature.
        }

        SignatureException v3Exception = null;
        try {
            byte[] digest = getBestV3Digest(apk, zipSections);
            sigSchemeToDigest.put(VERSION_APK_SIGNATURE_SCHEME_V3, digest);
        } catch (SignatureException e) {
            v3Exception = e;
        }

        SignatureException v2Exception = null;
        try {
            byte[] digest = getBestV2Digest(apk, zipSections);
            sigSchemeToDigest.put(VERSION_APK_SIGNATURE_SCHEME_V2, digest);
        } catch (SignatureException e) {
            v2Exception = e;
        }

        if (!sigSchemeToDigest.isEmpty()
                || (outV31SignerDigests != null && !outV31SignerDigests.isEmpty())) {
            return sigSchemeToDigest;
        }

        throw new IOException(
                "Failed to obtain v2/v3 digest, v3 exception: " + v3Exception + ", v2 exception: "
                        + v2Exception);
    }

    private static final class V3SignerDigest {
        final int minSdkVersion;
        final int maxSdkVersion;
        final boolean targetsDevRelease;
        final byte[] encodedCert;
        final byte[] digest;

        V3SignerDigest(
                int minSdkVersion,
                int maxSdkVersion,
                boolean targetsDevRelease,
                byte[] encodedCert,
                byte[] digest) {
            this.minSdkVersion = minSdkVersion;
            this.maxSdkVersion = maxSdkVersion;
            this.targetsDevRelease = targetsDevRelease;
            this.encodedCert = encodedCert;
            this.digest = digest;
        }
    }

    private static List<V3SignerDigest> getV31SignerDigests(
            DataSource apk, ApkUtils.ZipSections zipSections) throws SignatureException {
        final Set<ContentDigestAlgorithm> contentDigestsToVerify = new HashSet<>(1);
        final ApkSigningBlockUtils.Result result =
                new ApkSigningBlockUtils.Result(VERSION_APK_SIGNATURE_SCHEME_V31);
        try {
            final SignatureInfo signatureInfo =
                    ApkSigningBlockUtils.findSignature(
                            apk, zipSections, APK_SIGNATURE_SCHEME_V31_BLOCK_ID, result);
            final ByteBuffer apkSignatureSchemeV31Block = signatureInfo.signatureBlock;
            V3SchemeVerifier.parseSigners(
                    apkSignatureSchemeV31Block, contentDigestsToVerify, result);
        } catch (Exception e) {
            throw new SignatureException("Failed to extract and parse v3.1 block", e);
        }

        if (result.signers.isEmpty()) {
            throw new SignatureException(
                    "Should have at least one v3.1 signer, errors: " + result.getErrors());
        }

        List<ApkSigningBlockUtils.Result.SignerInfo> sortedSigners =
                new ArrayList<>(result.signers);
        for (ApkSigningBlockUtils.Result.SignerInfo signer : sortedSigners) {
            if (signer.containsErrors()) {
                throw new SignatureException("Parsing failed: " + signer.getErrors());
            }
            if (signer.certs.isEmpty()) {
                throw new SignatureException("V3.1 signer has no certificates");
            }
        }
        sortedSigners.sort((a, b) -> {
            int cmp = Integer.compare(a.minSdkVersion, b.minSdkVersion);
            if (cmp != 0) {
                return cmp;
            }
            return Boolean.compare(
                    V3SchemeVerifier.signerTargetsDevRelease(a),
                    V3SchemeVerifier.signerTargetsDevRelease(b));
        });

        // V4.2 allows the lowest-SDK V3.1 signer to share its maxSdkVersion boundary (N >= 37)
        // with a single development-release V3.1 signer emitted as a dev-flagged 0x1b93ad61
        // extension entry; all other V3.1 SDK overlaps are rejected.
        for (int i = 0; i < sortedSigners.size(); i++) {
            ApkSigningBlockUtils.Result.SignerInfo a = sortedSigners.get(i);
            boolean aDev = V3SchemeVerifier.signerTargetsDevRelease(a);
            for (int j = i + 1; j < sortedSigners.size(); j++) {
                ApkSigningBlockUtils.Result.SignerInfo b = sortedSigners.get(j);
                boolean bDev = V3SchemeVerifier.signerTargetsDevRelease(b);
                if (a.minSdkVersion <= b.maxSdkVersion && b.minSdkVersion <= a.maxSdkVersion) {
                    boolean allowedLegacyToDevBoundary =
                            (i == 0)
                                    && !aDev
                                    && bDev
                                    && (a.maxSdkVersion == b.minSdkVersion)
                                    && (b.minSdkVersion >= AndroidSdkVersion.C);
                    if (allowedLegacyToDevBoundary) {
                        continue;
                    }
                    if (aDev || bDev) {
                        throw new SignatureException(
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
                    throw new SignatureException(
                            "V4 signature scheme does not support V3.1 signers with overlapping"
                                    + " SDK ranges: ["
                                    + a.minSdkVersion
                                    + ", "
                                    + a.maxSdkVersion
                                    + "] and ["
                                    + b.minSdkVersion
                                    + ", "
                                    + b.maxSdkVersion
                                    + "]");
                }
            }
        }

        List<V3SignerDigest> digests = new ArrayList<>(sortedSigners.size());
        for (ApkSigningBlockUtils.Result.SignerInfo signer : sortedSigners) {
            try {
                digests.add(
                        new V3SignerDigest(
                                signer.minSdkVersion,
                                signer.maxSdkVersion,
                                V3SchemeVerifier.signerTargetsDevRelease(signer),
                                signer.certs.get(0).getEncoded(),
                                pickBestDigest(signer.contentDigests)));
            } catch (CertificateEncodingException e) {
                throw new SignatureException("Failed to encode V3.1 signer certificate", e);
            }
        }
        return digests;
    }

    private static byte[] getBestV3Digest(DataSource apk, ApkUtils.ZipSections zipSections)
            throws SignatureException {
        final Set<ContentDigestAlgorithm> contentDigestsToVerify = new HashSet<>(1);
        final ApkSigningBlockUtils.Result result =
                new ApkSigningBlockUtils.Result(VERSION_APK_SIGNATURE_SCHEME_V3);
        try {
            final SignatureInfo signatureInfo =
                    ApkSigningBlockUtils.findSignature(
                            apk, zipSections, APK_SIGNATURE_SCHEME_V3_BLOCK_ID, result);
            final ByteBuffer apkSignatureSchemeV3Block = signatureInfo.signatureBlock;
            V3SchemeVerifier.parseSigners(apkSignatureSchemeV3Block, contentDigestsToVerify,
                    result);
        } catch (Exception e) {
            throw new SignatureException("Failed to extract and parse v3 block", e);
        }

        if (result.signers.size() != 1) {
            throw new SignatureException("Should only have one signer, errors: " + result.getErrors());
        }

        ApkSigningBlockUtils.Result.SignerInfo signer = result.signers.get(0);
        if (signer.containsErrors()) {
            throw new SignatureException("Parsing failed: " + signer.getErrors());
        }

        final List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> contentDigests =
                result.signers.get(0).contentDigests;
        return pickBestDigest(contentDigests);
    }

    /**
     * Per-signer preferred V4 digests extracted from an APK's V3.2 hybrid signing block.
     *
     * <p>The classical and PQC signers in a V3.2 block may use different content digest algorithms
     * (e.g., {@code CHUNKED_SHA256} for RSA-2048 vs {@code CHUNKED_SHA512} for ML-DSA). Their
     * digests are never merged; each V4 record carries its own signer's preferred digest.
     */
    public static final class HybridDigests {
        public final X509Certificate classicalCert;
        public final byte[] classicalDigest;
        public final X509Certificate pqcCert;
        public final byte[] pqcDigest;

        public HybridDigests(
                X509Certificate classicalCert,
                byte[] classicalDigest,
                X509Certificate pqcCert,
                byte[] pqcDigest) {
            this.classicalCert = Objects.requireNonNull(classicalCert, "classicalCert");
            this.classicalDigest = Objects.requireNonNull(classicalDigest, "classicalDigest");
            this.pqcCert = Objects.requireNonNull(pqcCert, "pqcCert");
            this.pqcDigest = Objects.requireNonNull(pqcDigest, "pqcDigest");
        }

        /**
         * Returns the preferred V4 digest for {@code cert}, matching by encoded DER bytes.
         */
        public byte[] getDigestForCertificate(X509Certificate cert)
                throws CertificateEncodingException {
            byte[] encoded = cert.getEncoded();
            if (Arrays.equals(encoded, classicalCert.getEncoded())) {
                return classicalDigest;
            }
            if (Arrays.equals(encoded, pqcCert.getEncoded())) {
                return pqcDigest;
            }
            return null;
        }
    }

    /**
     * Extracts the V3.2 hybrid signing block from {@code apk}, parses its two signers, and returns
     * each signer's own preferred V4 digest ({@code CHUNKED_SHA512} &gt;
     * {@code VERITY_CHUNKED_SHA256} &gt; {@code CHUNKED_SHA256}) without merging the two signers'
     * digest lists.
     *
     * <p>Both an absent V3.2 block and a malformed V3.2 block throw {@link SignatureException}
     * because this helper is only invoked when generating a {@code 0x70e1c89f} V4.2 extension
     * entry, where either condition is a fatal signing precondition failure.
     */
    public static HybridDigests getV32SignerDigests(
            DataSource apk, ApkUtils.ZipSections zipSections) throws SignatureException {
        final Set<ContentDigestAlgorithm> contentDigestsToVerify = new HashSet<>(1);
        final ApkSigningBlockUtils.Result result =
                new ApkSigningBlockUtils.Result(VERSION_APK_SIGNATURE_SCHEME_V32);
        try {
            final SignatureInfo signatureInfo =
                    ApkSigningBlockUtils.findSignature(
                            apk, zipSections, APK_SIGNATURE_SCHEME_V32_BLOCK_ID, result);
            final ByteBuffer apkSignatureSchemeV32Block = signatureInfo.signatureBlock;
            V3SchemeVerifier.parseSigners(
                    apkSignatureSchemeV32Block, contentDigestsToVerify, result);
        } catch (Exception e) {
            throw new SignatureException("Failed to extract and parse v3.2 block", e);
        }

        if (result.containsErrors()) {
            throw new SignatureException("Failed to parse v3.2 block: " + result.getErrors());
        }
        if (result.signers.size() != 2) {
            throw new SignatureException(
                    "V3.2 block must have exactly two signers, found "
                            + result.signers.size()
                            + ", errors: "
                            + result.getErrors());
        }

        ApkSigningBlockUtils.Result.SignerInfo classicalSigner = null;
        ApkSigningBlockUtils.Result.SignerInfo pqcSigner = null;
        for (ApkSigningBlockUtils.Result.SignerInfo signer : result.signers) {
            if (signer.containsErrors()) {
                throw new SignatureException("V3.2 signer parsing failed: " + signer.getErrors());
            }
            if (signer.certs.isEmpty()) {
                throw new SignatureException("V3.2 signer has no certificates");
            }
            if (ApkSigningBlockUtils.isPqcSigner(signer.certs)) {
                pqcSigner = signer;
            } else {
                classicalSigner = signer;
            }
        }
        if (classicalSigner == null || pqcSigner == null) {
            throw new SignatureException(
                    "V3.2 block must contain one classical signer and one PQC signer");
        }

        byte[] classicalDigest = pickBestDigestForV4(classicalSigner.contentDigests);
        byte[] pqcDigest = pickBestDigestForV4(pqcSigner.contentDigests);
        return new HybridDigests(
                classicalSigner.certs.get(0),
                classicalDigest,
                pqcSigner.certs.get(0),
                pqcDigest);
    }

    static byte[] pickBestDigestForV4(
            List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> contentDigests)
            throws SignatureException {
        if (contentDigests == null || contentDigests.isEmpty()) {
            throw new SignatureException("Should have at least one digest");
        }
        Map<ContentDigestAlgorithm, byte[]> digestsByAlgorithm = new HashMap<>();
        for (ApkSigningBlockUtils.Result.SignerInfo.ContentDigest contentDigest : contentDigests) {
            SignatureAlgorithm signatureAlgorithm =
                    SignatureAlgorithm.findById(contentDigest.getSignatureAlgorithmId());
            if (signatureAlgorithm == null) {
                continue;
            }
            ContentDigestAlgorithm contentDigestAlgorithm =
                    signatureAlgorithm.getContentDigestAlgorithm();
            if (!isSupported(contentDigestAlgorithm, true)) {
                continue;
            }
            digestsByAlgorithm.put(contentDigestAlgorithm, contentDigest.getValue());
        }
        byte[] bestDigest = ApkSigningBlockUtils.pickBestDigestForV4(digestsByAlgorithm);
        if (bestDigest == null) {
            throw new SignatureException("Failed to find a supported digest in the source APK");
        }
        return bestDigest;
    }

    private static byte[] getBestV2Digest(DataSource apk, ApkUtils.ZipSections zipSections)
            throws SignatureException {
        final Set<ContentDigestAlgorithm> contentDigestsToVerify = new HashSet<>(1);
        final Set<Integer> foundApkSigSchemeIds = new HashSet<>(1);
        final ApkSigningBlockUtils.Result result = new ApkSigningBlockUtils.Result(
                ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V2);
        try {
            final SignatureInfo signatureInfo =
                    ApkSigningBlockUtils.findSignature(apk, zipSections,
                            APK_SIGNATURE_SCHEME_V2_BLOCK_ID, result);
            final ByteBuffer apkSignatureSchemeV2Block = signatureInfo.signatureBlock;
            V2SchemeVerifier.parseSigners(
                    apkSignatureSchemeV2Block,
                    contentDigestsToVerify,
                    Collections.emptyMap(),
                    foundApkSigSchemeIds,
                    Integer.MAX_VALUE,
                    Integer.MAX_VALUE,
                    result);
        } catch (Exception e) {
            throw new SignatureException("Failed to extract and parse v2 block", e);
        }

        if (result.signers.size() != 1) {
            throw new SignatureException("Should only have one signer, errors: " + result.getErrors());
        }

        ApkSigningBlockUtils.Result.SignerInfo signer = result.signers.get(0);
        if (signer.containsErrors()) {
            throw new SignatureException("Parsing failed: " + signer.getErrors());
        }

        final List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> contentDigests =
                signer.contentDigests;
        return pickBestDigest(contentDigests);
    }

    private static byte[] pickBestDigest(
            List<ApkSigningBlockUtils.Result.SignerInfo.ContentDigest> contentDigests)
            throws SignatureException {
        return pickBestDigestForV4(contentDigests);
    }

    private static boolean isSupported(final ContentDigestAlgorithm contentDigestAlgorithm,
            boolean forV3Digest) {
        if (contentDigestAlgorithm == null) {
            return false;
        }
        if (contentDigestAlgorithm == ContentDigestAlgorithm.CHUNKED_SHA256
                || contentDigestAlgorithm == ContentDigestAlgorithm.CHUNKED_SHA512
                || (forV3Digest
                     && contentDigestAlgorithm == ContentDigestAlgorithm.VERITY_CHUNKED_SHA256)) {
            return true;
        }
        return false;
    }

    private static Pair<Integer, Byte> convertToV4HashingInfo(ContentDigestAlgorithm algorithm)
            throws NoSuchAlgorithmException {
        switch (algorithm) {
            case VERITY_CHUNKED_SHA256:
                return Pair.of(V4Signature.HASHING_ALGORITHM_SHA256,
                        V4Signature.LOG2_BLOCK_SIZE_4096_BYTES);
            default:
                throw new NoSuchAlgorithmException(
                        "Invalid hash algorithm, only SHA2-256 over 4 KB chunks supported.");
        }
    }
}
