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

package com.android.apksig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * APK Signature Scheme v4 / v4.2 artifacts generated for an APK by {@link
 * DefaultApkSignerEngine#produceV4SignatureArtifacts(com.android.apksig.util.DataSource)}.
 */
public final class V4SignatureArtifacts {
    private static final byte[] EMPTY_BYTES = new byte[0];

    private final byte[] mIncFsSignature;
    private final byte[] mExtensionRegion;
    private final byte[] mDeviceIdsig;
    private final byte[] mMerkleTree;
    private final List<String> mWarnings;

    V4SignatureArtifacts(
            byte[] incFsSignature,
            byte[] extensionRegion,
            byte[] deviceIdsig,
            byte[] merkleTree,
            List<String> warnings) {
        mIncFsSignature = incFsSignature != null ? incFsSignature.clone() : EMPTY_BYTES;
        mExtensionRegion = extensionRegion != null ? extensionRegion.clone() : EMPTY_BYTES;
        mDeviceIdsig = deviceIdsig != null ? deviceIdsig.clone() : EMPTY_BYTES;
        mMerkleTree = merkleTree != null ? merkleTree.clone() : EMPTY_BYTES;
        mWarnings =
                (warnings != null && !warnings.isEmpty())
                        ? Collections.unmodifiableList(new ArrayList<>(warnings))
                        : Collections.emptyList();
    }

    /**
     * Returns the legacy V4 signature header ({@code version || hashing_info || signing_infos}, at
     * most 8,096 bytes), suitable for passing as the IncFS signature argument. Identical to what
     * {@link DefaultApkSignerEngine#produceV4Signature(com.android.apksig.util.DataSource,
     * java.io.OutputStream)} writes.
     *
     * @return a defensive copy of the legacy IncFS V4 signature header bytes
     */
    public byte[] getIncFsSignature() {
        return mIncFsSignature.clone();
    }

    /**
     * Returns the serialized V4.2 {@code extension_region} ({@code entries || uint32 entries_size
     * || uint64 magic}), or an empty array when the APK has no V4.2 extension entries (for example,
     * no hybrid or PQC signer).
     *
     * @return a defensive copy of the V4.2 extension region bytes, or an empty array if absent
     */
    public byte[] getExtensionRegion() {
        return mExtensionRegion.clone();
    }

    /**
     * Returns the complete tree-elided on-device {@code <apk>.idsig} ({@code version ||
     * hashing_info || signing_infos || uint32(0) || extension_region}). For an APK without a V4.2
     * extension region, this is {@code legacy header || uint32(0)}.
     *
     * @return a defensive copy of the tree-elided on-device {@code .idsig} bytes
     */
    public byte[] getDeviceIdsig() {
        return mDeviceIdsig.clone();
    }

    /**
     * Returns the raw fs-verity Merkle tree ({@code verity_tree} contents), identical to what
     * {@link DefaultApkSignerEngine#produceV4Signature(com.android.apksig.util.DataSource,
     * java.io.OutputStream)} returns.
     *
     * @return a defensive copy of the raw Merkle tree bytes
     */
    public byte[] getMerkleTree() {
        return mMerkleTree.clone();
    }

    /**
     * Returns non-fatal warnings emitted while generating these V4 / V4.2 signature artifacts.
     *
     * @return an unmodifiable list of warning messages
     */
    public List<String> getWarnings() {
        return mWarnings;
    }
}
