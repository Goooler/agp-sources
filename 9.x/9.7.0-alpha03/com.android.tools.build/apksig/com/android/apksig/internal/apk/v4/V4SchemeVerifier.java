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

import static com.android.apksig.internal.apk.ApkSigningBlockUtils.toHex;

import com.android.apksig.ApkVerifier;
import com.android.apksig.ApkVerifier.Issue;
import com.android.apksig.internal.apk.ApkSigningBlockUtils;
import com.android.apksig.internal.apk.ContentDigestAlgorithm;
import com.android.apksig.internal.apk.SignatureAlgorithm;
import com.android.apksig.internal.apk.v3.V3SchemeConstants;
import com.android.apksig.internal.util.GuaranteedEncodedFormX509Certificate;
import com.android.apksig.internal.util.Pair;
import com.android.apksig.internal.util.X509CertificateUtils;
import com.android.apksig.util.DataSource;
import com.android.apksig.util.DataSources;
import com.android.apksig.util.RunnablesExecutor;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * APK Signature Scheme V4 verifier.
 * <p>
 * Verifies the serialized V4Signature file against an APK.
 */
public abstract class V4SchemeVerifier {
    /**
     * Hidden constructor to prevent instantiation.
     */
    private V4SchemeVerifier() {
    }

    /**
     * <p>
     * The main goals of the verifier are: 1) parse V4Signature file fields 2) verifies the PKCS7
     * signature block against the raw root hash bytes in the proto field 3) verifies that the raw
     * root hash matches with the actual hash tree root of the give APK 4) if the file contains a
     * verity tree, verifies that it matches with the actual verity tree computed from the given
     * APK.
     * </p>
     */
    public static ApkSigningBlockUtils.Result verify(DataSource apk, File v4SignatureFile)
            throws IOException, NoSuchAlgorithmException {
        try (RandomAccessFile raf = new RandomAccessFile(v4SignatureFile, "r")) {
            DataSource idsigDataSource = DataSources.asDataSource(raf);
            Pair<V4Signature, Long> headerAndTreeEnd = V4Signature.readFrom(idsigDataSource);
            final V4Signature signature = headerAndTreeEnd.getFirst();
            final long verityTreeEnd = headerAndTreeEnd.getSecond();
            final long treeFieldOffset =
                    4L
                            + 4L
                            + signature.hashingInfo.length
                            + 4L
                            + signature.signingInfos.length;
            final ApkSigningBlockUtils.Result result = new ApkSigningBlockUtils.Result(
                    ApkSigningBlockUtils.VERSION_APK_SIGNATURE_SCHEME_V4);

            final byte[] tree;
            if (verityTreeEnd < 0) {
                // V4Signature.readFrom returns -1 on a truncated or negative-length verity_tree
                // (including 1-3 trailing bytes after signing_infos); reuse
                // V4_SIG_APK_TREE_DID_NOT_VERIFY (whose format string ignores its arguments).
                result.addError(
                        Issue.V4_SIG_APK_TREE_DID_NOT_VERIFY,
                        ContentDigestAlgorithm.VERITY_CHUNKED_SHA256,
                        "",
                        "");
                return result;
            } else if (verityTreeEnd == treeFieldOffset) {
                tree = new byte[0];
            } else {
                int treeLen =
                        idsigDataSource
                                .getByteBuffer(treeFieldOffset, 4)
                                .order(ByteOrder.LITTLE_ENDIAN)
                                .getInt();
                if (treeLen < 0) {
                    result.addError(
                            Issue.V4_SIG_APK_TREE_DID_NOT_VERIFY,
                            ContentDigestAlgorithm.VERITY_CHUNKED_SHA256,
                            "",
                            "");
                    return result;
                }
                tree = new byte[treeLen];
                if (treeLen > 0) {
                    idsigDataSource.copyTo(treeFieldOffset + 4L, treeLen, ByteBuffer.wrap(tree));
                }
            }

            V4Signature.HashingInfo hashingInfo = V4Signature.HashingInfo.fromByteArray(
                    signature.hashingInfo);

            V4Signature.SigningInfos signingInfos = V4Signature.SigningInfos.fromByteArray(
                    signature.signingInfos);

            final ApkSigningBlockUtils.Result.SignerInfo signerInfo;

            // Verify the primary signature over signedData (or record placeholder default signer).
            {
                V4Signature.SigningInfo signingInfo = signingInfos.signingInfo;
                if (signingInfo.signatureAlgorithmId
                        == V4ExtensionRegion.PLACEHOLDER_SIGNATURE_ALGORITHM_ID) {
                    if (!isEmptyByteField(signingInfo.apkDigest)
                            || !isEmptyByteField(signingInfo.certificate)
                            || !isEmptyByteField(signingInfo.additionalData)
                            || !isEmptyByteField(signingInfo.publicKey)
                            || !isEmptyByteField(signingInfo.signature)) {
                        result.addError(Issue.V4_SIG_MALFORMED_SIGNERS, 1);
                        return result;
                    }
                    result.isDefaultSignerPlaceholder = true;
                    signerInfo = null;
                } else {
                    final byte[] signedData = V4Signature.getSignedData(apk.size(), hashingInfo,
                            signingInfo);
                    signerInfo =
                            parseAndVerifySignatureBlock(
                                    signingInfo, signedData, /* allowPqc= */ false, 0);
                    result.signers.add(signerInfo);
                    if (result.containsErrors()) {
                        return result;
                    }
                }
            }

            // Verify all subsequent signatures in the legacy header.
            for (V4Signature.SigningInfoBlock signingInfoBlock : signingInfos.signingInfoBlocks) {
                if (signingInfoBlock.blockId
                        != V3SchemeConstants.APK_SIGNATURE_SCHEME_V31_BLOCK_ID) {
                    result.addError(Issue.V41_SIG_UNKNOWN_BLOCK_ID, signingInfoBlock.blockId);
                    return result;
                }
                V4Signature.SigningInfo signingInfo = V4Signature.SigningInfo.fromByteArray(
                        signingInfoBlock.signingInfo);
                final byte[] signedData = V4Signature.getSignedData(apk.size(), hashingInfo,
                        signingInfo);
                ApkSigningBlockUtils.Result.SignerInfo blockSignerInfo =
                        parseAndVerifySignatureBlock(
                                signingInfo,
                                signedData,
                                /* allowPqc= */ false,
                                result.signers.size());
                blockSignerInfo.blockId = signingInfoBlock.blockId;
                result.signers.add(blockSignerInfo);
                if (result.containsErrors()) {
                    return result;
                }
            }

            // Parse and verify the optional V4.2 extension region.
            final V4ExtensionRegion.ParseResult extensionParseResult;
            try {
                extensionParseResult = V4ExtensionRegion.parse(idsigDataSource, verityTreeEnd);
            } catch (IOException e) {
                result.addError(Issue.V42_SIG_MALFORMED_ENTRY, e.getMessage());
                return result;
            }

            boolean hasVerifiedV42EntrySigner = false;
            if (extensionParseResult.isMalformed()) {
                result.addWarning(
                        Issue.V42_SIG_MALFORMED_EXTENSION_REGION,
                        extensionParseResult.absentReason);
            } else if (extensionParseResult.isPresent()) {
                for (V4ExtensionRegion.Entry entry : extensionParseResult.entries) {
                    if (!(entry instanceof V4ExtensionRegion.EntryV1)) {
                        result.addWarning(
                                Issue.V42_SIG_UNSUPPORTED_ENTRY_VERSION,
                                entry.blockId,
                                entry.entryVersion);
                        result.v42Entries.add(
                                new ApkSigningBlockUtils.Result.V42EntryInfo(
                                        entry.blockId,
                                        entry.minSdkVersion,
                                        entry.maxSdkVersion,
                                        entry.entryVersion,
                                        entry.flags,
                                        Collections.emptyList()));
                        continue;
                    }
                    V4ExtensionRegion.EntryV1 v1Entry = (V4ExtensionRegion.EntryV1) entry;
                    byte[] entryPrefix = v1Entry.encodePrefix();
                    List<ApkSigningBlockUtils.Result.SignerInfo> entrySigners =
                            new ArrayList<>(v1Entry.signingInfos.size());
                    for (int i = 0; i < v1Entry.signingInfos.size(); i++) {
                        V4Signature.SigningInfo signingInfo = v1Entry.signingInfos.get(i);
                        final byte[] signedData =
                                V4Signature.getSignedDataV42(
                                        apk.size(), hashingInfo, signingInfo, entryPrefix);
                        ApkSigningBlockUtils.Result.SignerInfo entrySignerInfo =
                                parseAndVerifySignatureBlock(
                                        signingInfo, signedData, /* allowPqc= */ true, i);
                        entrySignerInfo.blockId = v1Entry.blockId;
                        entrySignerInfo.minSdkVersion = v1Entry.minSdkVersion;
                        entrySignerInfo.maxSdkVersion = v1Entry.maxSdkVersion;
                        entrySigners.add(entrySignerInfo);
                        if (!entrySignerInfo.containsErrors()) {
                            hasVerifiedV42EntrySigner = true;
                        }
                    }
                    result.v42Entries.add(
                            new ApkSigningBlockUtils.Result.V42EntryInfo(
                                    v1Entry.blockId,
                                    v1Entry.minSdkVersion,
                                    v1Entry.maxSdkVersion,
                                    v1Entry.entryVersion,
                                    v1Entry.flags,
                                    entrySigners));
                    if (result.containsErrors()) {
                        return result;
                    }
                }
            }

            // The verifier accepts placeholder + V4.1 (matching the platform) even though the
            // signer is stricter and rejects combining a placeholder default signer with V4.1.
            if (result.isDefaultSignerPlaceholder
                    && result.signers.isEmpty()
                    && !hasVerifiedV42EntrySigner) {
                result.addError(Issue.V4_SIG_PLACEHOLDER_REQUIRES_SIGNER);
                return result;
            }

            // Check if the root hash and the tree are correct.
            verifyRootHashAndTree(apk, result, signerInfo, hashingInfo.rawRootHash, tree);
            if (!result.containsErrors()) {
                result.verified = true;
            }

            return result;
        }
    }

    private static boolean isEmptyByteField(byte[] field) {
        return field == null || field.length == 0;
    }

    /**
     * Parses the provided signature block and populates the {@code result}.
     * <p>
     * This verifies {@signingInfo} over {@code signedData}, as well as parsing the certificate
     * contained in the signature block. This method adds one or more errors to the {@code result}.
     */
    private static ApkSigningBlockUtils.Result.SignerInfo parseAndVerifySignatureBlock(
            V4Signature.SigningInfo signingInfo,
            final byte[] signedData,
            boolean allowPqc,
            int signerIndex)
            throws NoSuchAlgorithmException {
        final ApkSigningBlockUtils.Result.SignerInfo result =
                new ApkSigningBlockUtils.Result.SignerInfo();
        result.index = signerIndex;

        final int sigAlgorithmId = signingInfo.signatureAlgorithmId;
        final byte[] sigBytes = signingInfo.signature;
        result.signatures.add(
                new ApkSigningBlockUtils.Result.SignerInfo.Signature(sigAlgorithmId, sigBytes));

        SignatureAlgorithm signatureAlgorithm = SignatureAlgorithm.findById(sigAlgorithmId);
        if (signatureAlgorithm == null) {
            result.addError(Issue.V4_SIG_UNKNOWN_SIG_ALGORITHM, sigAlgorithmId);
            return result;
        }
        if (!allowPqc && signatureAlgorithm == SignatureAlgorithm.ML_DSA) {
            result.addError(Issue.V4_SIG_PQC_IN_LEGACY_SLOT, signatureAlgorithm);
            return result;
        }

        String jcaSignatureAlgorithm =
                signatureAlgorithm.getJcaSignatureAlgorithmAndParams().getFirst();
        AlgorithmParameterSpec jcaSignatureAlgorithmParams =
                signatureAlgorithm.getJcaSignatureAlgorithmAndParams().getSecond();

        String keyAlgorithm = signatureAlgorithm.getJcaKeyAlgorithm();

        final byte[] publicKeyBytes = signingInfo.publicKey;
        PublicKey publicKey;
        try {
            publicKey = KeyFactory.getInstance(keyAlgorithm).generatePublic(
                    new X509EncodedKeySpec(publicKeyBytes));
        } catch (Exception e) {
            result.addError(Issue.V4_SIG_MALFORMED_PUBLIC_KEY, e);
            return result;
        }

        try {
            Signature sig = Signature.getInstance(jcaSignatureAlgorithm);
            sig.initVerify(publicKey);
            if (jcaSignatureAlgorithmParams != null) {
                sig.setParameter(jcaSignatureAlgorithmParams);
            }
            sig.update(signedData);
            if (!sig.verify(sigBytes)) {
                result.addError(Issue.V4_SIG_DID_NOT_VERIFY, signatureAlgorithm);
                return result;
            }
            result.verifiedSignatures.put(signatureAlgorithm, sigBytes);
        } catch (InvalidKeyException | InvalidAlgorithmParameterException
                | SignatureException e) {
            result.addError(Issue.V4_SIG_VERIFY_EXCEPTION, signatureAlgorithm, e);
            return result;
        }

        if (signingInfo.certificate == null) {
            result.addError(Issue.V4_SIG_NO_CERTIFICATE);
            return result;
        }

        final X509Certificate certificate;
        try {
            // Wrap the cert so that the result's getEncoded returns exactly the original encoded
            // form. Without this, getEncoded may return a different form from what was stored in
            // the signature. This is because some X509Certificate(Factory) implementations
            // re-encode certificates.
            certificate = new GuaranteedEncodedFormX509Certificate(
                    X509CertificateUtils.generateCertificate(signingInfo.certificate),
                    signingInfo.certificate);
        } catch (CertificateException e) {
            result.addError(Issue.V4_SIG_MALFORMED_CERTIFICATE, e);
            return result;
        }
        result.certs.add(certificate);

        byte[] certificatePublicKeyBytes;
        try {
            certificatePublicKeyBytes = ApkSigningBlockUtils.encodePublicKey(
                    certificate.getPublicKey());
        } catch (InvalidKeyException e) {
            System.out.println("Caught an exception encoding the public key: " + e);
            e.printStackTrace();
            certificatePublicKeyBytes = certificate.getPublicKey().getEncoded();
        }
        if (!Arrays.equals(publicKeyBytes, certificatePublicKeyBytes)) {
            result.addError(
                    Issue.V4_SIG_PUBLIC_KEY_MISMATCH_BETWEEN_CERTIFICATE_AND_SIGNATURES_RECORD,
                    ApkSigningBlockUtils.toHex(certificatePublicKeyBytes),
                    ApkSigningBlockUtils.toHex(publicKeyBytes));
            return result;
        }

        // Add apk digest from the file to the result.
        ApkSigningBlockUtils.Result.SignerInfo.ContentDigest contentDigest =
                new ApkSigningBlockUtils.Result.SignerInfo.ContentDigest(
                        0 /* signature algorithm id doesn't matter here */, signingInfo.apkDigest);
        result.contentDigests.add(contentDigest);

        return result;
    }

    private static void verifyRootHashAndTree(
            DataSource apkContent,
            ApkSigningBlockUtils.Result result,
            ApkSigningBlockUtils.Result.SignerInfo signerInfo,
            byte[] expectedDigest,
            byte[] expectedTree)
            throws IOException, NoSuchAlgorithmException {
        ApkSigningBlockUtils.VerityTreeAndDigest actualContentDigestInfo =
                ApkSigningBlockUtils.computeChunkVerityTreeAndDigest(
                        RunnablesExecutor.MULTI_THREADED, apkContent, null);

        ContentDigestAlgorithm algorithm = actualContentDigestInfo.contentDigestAlgorithm;
        final byte[] actualDigest = actualContentDigestInfo.rootHash;
        final byte[] actualTree = actualContentDigestInfo.tree;

        if (!Arrays.equals(expectedDigest, actualDigest)) {
            if (signerInfo != null) {
                signerInfo.addError(
                        ApkVerifier.Issue.V4_SIG_APK_ROOT_DID_NOT_VERIFY,
                        algorithm,
                        toHex(expectedDigest),
                        toHex(actualDigest));
            } else {
                result.addError(
                        ApkVerifier.Issue.V4_SIG_APK_ROOT_DID_NOT_VERIFY,
                        algorithm,
                        toHex(expectedDigest),
                        toHex(actualDigest));
            }
            return;
        }
        // Only check verity tree if it is not empty
        if (expectedTree != null
                && expectedTree.length > 0
                && !Arrays.equals(expectedTree, actualTree)) {
            if (signerInfo != null) {
                signerInfo.addError(
                        ApkVerifier.Issue.V4_SIG_APK_TREE_DID_NOT_VERIFY,
                        algorithm,
                        toHex(expectedDigest),
                        toHex(actualDigest));
            } else {
                result.addError(
                        ApkVerifier.Issue.V4_SIG_APK_TREE_DID_NOT_VERIFY,
                        algorithm,
                        toHex(expectedDigest),
                        toHex(actualDigest));
            }
            return;
        }

        for (ApkSigningBlockUtils.Result.SignerInfo s : result.signers) {
            s.verifiedContentDigests.put(algorithm, actualDigest);
        }
        for (ApkSigningBlockUtils.Result.V42EntryInfo entry : result.v42Entries) {
            for (ApkSigningBlockUtils.Result.SignerInfo entrySigner : entry.signers) {
                entrySigner.verifiedContentDigests.put(algorithm, actualDigest);
            }
        }
    }
}
