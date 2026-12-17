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

package com.android.apksig.internal.apk.v4;

import com.android.apksig.util.DataSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * APK Signature Scheme v4.2 extension region model, serializer, and parser.
 *
 * <p>Keep the shared format constants in sync with
 * {@code frameworks/base/core/java/android/os/incremental/V4Signature.java}.
 */
public final class V4ExtensionRegion {

    // Shared V4.2 constants. Keep identical to android.os.incremental.V4Signature.
    public static final long EXTENSION_REGION_MAGIC = 0x5458454749533456L; // "V4SIGEXT" LE
    /** Size of the trailer: {@code uint32 entries_size || uint64 magic}. */
    public static final int EXTENSION_TRAILER_SIZE = 12;
    public static final int MAX_EXTENSION_REGION_SIZE = 1 << 20; // 1 MiB
    public static final int MAX_EXTENSION_ENTRIES = 64;
    public static final int MAX_EXTENSION_ENTRY_SIZE = 256 * 1024;
    public static final int ENTRY_SELECTION_PREFIX_SIZE = 20;
    public static final int ENTRY_V1_PREFIX_SIZE = 24;
    public static final int ENTRY_VERSION_1 = 1;

    /**
     * Entry flag bit marking a V4.2 extension entry that targets a platform release under
     * development. Readers skip such an entry on a released ({@code "REL"}) build whose SDK version
     * equals the entry's {@code min_sdk_version}. All other flag bits are reserved: writers must
     * set them to {@code 0}, readers ignore them, and any format change requiring different parsing
     * or verification must bump {@code entry_version} instead of adding a flag bit.
     */
    public static final int ENTRY_FLAG_TARGETS_DEV_RELEASE = 0x1;

    public static final int PLACEHOLDER_SIGNATURE_ALGORITHM_ID = 0;

    private static final int MIN_SIGNING_INFO_WIRE_SIZE = 4 + 6 * 4;

    private V4ExtensionRegion() {}

    /** Reason why an extension region is treated as absent. */
    public enum AbsentReason {
        NONE,
        NO_TRAILER,
        ZERO_SIZE,
        TOO_LARGE,
        NOT_ADJACENT,
        ENTRY_OVERRUN,
        ENTRY_TOO_SHORT,
        TOO_MANY_ENTRIES,
    }

    /** Result of parsing the V4.2 extension region from an {@code .idsig} data source. */
    public static final class ParseResult {
        public static final ParseResult ABSENT =
                new ParseResult(Collections.emptyList(), AbsentReason.NO_TRAILER);

        public final List<Entry> entries;
        public final AbsentReason absentReason;

        private ParseResult(List<Entry> entries, AbsentReason absentReason) {
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.absentReason = absentReason;
        }

        public static ParseResult present(List<Entry> entries) {
            return new ParseResult(entries, AbsentReason.NONE);
        }

        public static ParseResult absent(AbsentReason reason) {
            if (reason == AbsentReason.NONE) {
                throw new IllegalArgumentException("Absent result must specify a non-NONE reason");
            }
            if (reason == AbsentReason.NO_TRAILER) {
                return ABSENT;
            }
            return new ParseResult(Collections.emptyList(), reason);
        }

        public boolean isPresent() {
            return absentReason == AbsentReason.NONE;
        }

        /**
         * Returns {@code true} if no valid extension region is present ({@link #absentReason} is
         * not {@link AbsentReason#NONE}), including when no trailer is present, the trailer magic
         * is corrupted, or bytes were appended after the extension region. Callers that require a
         * V4.2 extension region (for example, when a V3.2 hybrid or standalone PQC signing block
         * is selected) must reject any {@link #isAbsent()} result rather than checking
         * {@link #isMalformed()} alone.
         */
        public boolean isAbsent() {
            return absentReason != AbsentReason.NONE;
        }

        /**
         * Returns {@code true} only when a trailer with matching {@link #EXTENSION_REGION_MAGIC}
         * was found at the end of the file, but region-level framing failed ({@link #absentReason}
         * is neither {@link AbsentReason#NONE} nor {@link AbsentReason#NO_TRAILER}). A missing
         * trailer, a corrupted magic value, or bytes appended after the extension region map to
         * {@link AbsentReason#NO_TRAILER} ({@code isMalformed() == false}).
         */
        public boolean isMalformed() {
            return absentReason != AbsentReason.NONE && absentReason != AbsentReason.NO_TRAILER;
        }
    }

    /**
     * A single {@code v4_signer_entry} record in the extension region, carrying the
     * version-independent 20-byte selection prefix shared by every {@code entry_version}.
     */
    public abstract static class Entry {
        public final int entryVersion;
        public final int blockId;
        public final int minSdkVersion;
        public final int maxSdkVersion;

        /**
         * Entry selection flags bitmask. Bit 0 ({@link #ENTRY_FLAG_TARGETS_DEV_RELEASE}) marks an
         * entry targeting a platform release under development. Unrecognized bits are reserved:
         * writers must set them to {@code 0}, readers ignore them, and any change requiring
         * different parsing or verification must bump {@code entry_version} instead of adding a
         * flag bit.
         */
        public final int flags;

        /**
         * Constructs an entry with the version-independent 20-byte selection prefix fields.
         *
         * @param entryVersion the wire format version of the entry
         * @param blockId the APK Signing Block ID targeted by the entry
         * @param minSdkVersion the minimum Android SDK version (inclusive) targeted by the entry
         * @param maxSdkVersion the maximum Android SDK version (inclusive) targeted by the entry
         * @param flags the entry selection flags bitmask
         */
        Entry(int entryVersion, int blockId, int minSdkVersion, int maxSdkVersion, int flags) {
            this.entryVersion = entryVersion;
            this.blockId = blockId;
            this.minSdkVersion = minSdkVersion;
            this.maxSdkVersion = maxSdkVersion;
            this.flags = flags;
        }

        /**
         * Returns whether {@link #ENTRY_FLAG_TARGETS_DEV_RELEASE} is set in {@link #flags}.
         *
         * @return {@code true} if the entry targets a platform release under development, {@code
         *     false} otherwise
         */
        public boolean targetsDevRelease() {
            return (flags & ENTRY_FLAG_TARGETS_DEV_RELEASE) != 0;
        }
    }

    /**
     * An {@code entry_version == 1} entry: the only version this release can serialize or verify.
     */
    public static final class EntryV1 extends Entry {
        public final List<V4Signature.SigningInfo> signingInfos;

        /**
         * Constructs an {@code entry_version == 1} entry with the given selection prefix fields and
         * signer records.
         *
         * @param blockId the APK Signing Block ID targeted by this entry
         * @param minSdkVersion the minimum Android SDK version (inclusive) targeted by this entry
         * @param maxSdkVersion the maximum Android SDK version (inclusive) targeted by this entry
         * @param flags the entry selection flags bitmask (bit 0 = {@link
         *     #ENTRY_FLAG_TARGETS_DEV_RELEASE}; reserved bits must be {@code 0})
         * @param signingInfos the non-empty list of {@link V4Signature.SigningInfo} records
         * @throws IllegalArgumentException if {@code minSdkVersion > maxSdkVersion} or {@code
         *     signingInfos} is null, empty, or contains a null element
         */
        public EntryV1(
                int blockId,
                int minSdkVersion,
                int maxSdkVersion,
                int flags,
                List<V4Signature.SigningInfo> signingInfos) {
            super(ENTRY_VERSION_1, blockId, minSdkVersion, maxSdkVersion, flags);
            if (minSdkVersion > maxSdkVersion) {
                throw new IllegalArgumentException(
                        "Entry minSdkVersion ("
                                + minSdkVersion
                                + ") > maxSdkVersion ("
                                + maxSdkVersion
                                + ")");
            }
            if (signingInfos == null) {
                throw new IllegalArgumentException("signingInfos must not be null");
            }
            List<V4Signature.SigningInfo> copy = new ArrayList<>(signingInfos);
            if (copy.isEmpty()) {
                throw new IllegalArgumentException("Version 1 entry requires at least one signer");
            }
            for (V4Signature.SigningInfo si : copy) {
                if (si == null) {
                    throw new IllegalArgumentException("signingInfos must not contain null");
                }
            }
            this.signingInfos = Collections.unmodifiableList(copy);
        }

        /**
         * Encodes the 24-byte {@code entry_version == 1} prefix before {@code signing_info[]}
         * ({@code entry_version}, {@code block_id}, {@code min_sdk_version}, {@code
         * max_sdk_version}, {@code flags}, {@code signer_count}).
         *
         * @return the 24-byte little-endian encoded prefix
         */
        public byte[] encodePrefix() {
            return buildV1PrefixBytes(
                    blockId, minSdkVersion, maxSdkVersion, flags, signingInfos.size());
        }
    }

    /**
     * A header-only representation of an entry whose {@code entry_version} is not supported by
     * this release. Its body is skipped during parsing and it can neither be serialized nor
     * verified.
     */
    public static final class UnsupportedEntry extends Entry {
        private UnsupportedEntry(
                int entryVersion, int blockId, int minSdkVersion, int maxSdkVersion, int flags) {
            super(entryVersion, blockId, minSdkVersion, maxSdkVersion, flags);
            if (entryVersion == ENTRY_VERSION_1) {
                throw new IllegalArgumentException(
                        "UnsupportedEntry must not use ENTRY_VERSION_1");
            }
        }
    }

    /**
     * Builds the 24-byte {@code entry_version == 1} prefix before {@code signing_info[]} ({@code
     * entry_version}, {@code block_id}, {@code min_sdk_version}, {@code max_sdk_version}, {@code
     * flags}, {@code signer_count}).
     *
     * @param blockId the APK Signing Block ID targeted by the entry
     * @param minSdkVersion the minimum Android SDK version (inclusive) targeted by the entry
     * @param maxSdkVersion the maximum Android SDK version (inclusive) targeted by the entry
     * @param flags the entry selection flags bitmask
     * @param signerCount the number of {@code signing_info} records in the entry
     * @return the 24-byte little-endian encoded prefix
     */
    public static byte[] buildV1PrefixBytes(
            int blockId, int minSdkVersion, int maxSdkVersion, int flags, int signerCount) {
        ByteBuffer buf = ByteBuffer.allocate(ENTRY_V1_PREFIX_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(ENTRY_VERSION_1);
        buf.putInt(blockId);
        buf.putInt(minSdkVersion);
        buf.putInt(maxSdkVersion);
        buf.putInt(flags);
        buf.putInt(signerCount);
        return buf.array();
    }

    /**
     * Serializes the given list of {@code entry_version == 1} entries into a complete extension
     * region ({@code sized_bytes entries[] || uint32 entries_size || uint64 magic}).
     */
    public static byte[] serialize(List<EntryV1> entries) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("Extension region requires at least one entry");
        }
        if (entries.size() > MAX_EXTENSION_ENTRIES) {
            throw new IllegalArgumentException(
                    "Extension entry count "
                            + entries.size()
                            + " exceeds maximum "
                            + MAX_EXTENSION_ENTRIES);
        }

        for (int i = 0; i < entries.size(); i++) {
            EntryV1 a = entries.get(i);
            if (a == null) {
                throw new IllegalArgumentException("Extension entry must not be null");
            }
            if (a.minSdkVersion > a.maxSdkVersion) {
                throw new IllegalArgumentException(
                        "Entry minSdkVersion ("
                                + a.minSdkVersion
                                + ") > maxSdkVersion ("
                                + a.maxSdkVersion
                                + ")");
            }
            for (int j = i + 1; j < entries.size(); j++) {
                EntryV1 b = entries.get(j);
                if (b == null) {
                    throw new IllegalArgumentException("Extension entry must not be null");
                }
                if (a.blockId == b.blockId
                        && a.minSdkVersion <= b.maxSdkVersion
                        && b.minSdkVersion <= a.maxSdkVersion) {
                    throw new IllegalArgumentException(
                            "Overlapping SDK ranges for blockId 0x"
                                    + Integer.toHexString(a.blockId)
                                    + ": ["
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

        List<byte[]> serializedEntries = new ArrayList<>(entries.size());
        long entriesSize = 0;
        for (EntryV1 entry : entries) {
            byte[] entryBytes = serializeEntry(entry);
            serializedEntries.add(entryBytes);
            entriesSize += 4L + entryBytes.length;
        }

        if (entriesSize > MAX_EXTENSION_REGION_SIZE) {
            throw new IllegalArgumentException(
                    "Extension region entries_size "
                            + entriesSize
                            + " exceeds maximum "
                            + MAX_EXTENSION_REGION_SIZE);
        }

        ByteBuffer out =
                ByteBuffer.allocate((int) entriesSize + EXTENSION_TRAILER_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        for (byte[] entryBytes : serializedEntries) {
            V4Signature.writeBytes(out, entryBytes);
        }
        // entriesSize <= MAX_EXTENSION_REGION_SIZE, so it always fits in the uint32 field.
        out.putInt((int) entriesSize);
        out.putLong(EXTENSION_REGION_MAGIC);
        return out.array();
    }

    private static byte[] serializeEntry(EntryV1 entry) {
        if (entry.signingInfos.isEmpty()) {
            throw new IllegalArgumentException("Version 1 entry requires at least one signer");
        }
        byte[] prefix = entry.encodePrefix();
        List<byte[]> encodedSigningInfos = new ArrayList<>(entry.signingInfos.size());
        long totalEntrySize = prefix.length;
        for (V4Signature.SigningInfo si : entry.signingInfos) {
            byte[] siBytes = si.toByteArray();
            encodedSigningInfos.add(siBytes);
            totalEntrySize += 4L + siBytes.length;
        }
        if (totalEntrySize > MAX_EXTENSION_ENTRY_SIZE) {
            throw new IllegalArgumentException(
                    "Extension entry size "
                            + totalEntrySize
                            + " exceeds maximum "
                            + MAX_EXTENSION_ENTRY_SIZE);
        }
        ByteBuffer buf = ByteBuffer.allocate((int) totalEntrySize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(prefix);
        for (byte[] siBytes : encodedSigningInfos) {
            V4Signature.writeBytes(buf, siBytes);
        }
        return buf.array();
    }

    /**
     * Parses the V4.2 extension region from {@code idsig}, verifying that it starts at
     * {@code verityTreeEnd}.
     *
     * <p>A legacy header-only {@code .idsig} (with no extension region) may end right after
     * {@code signing_infos}, whereas any {@code .idsig} carrying a V4.2 extension region must
     * include the 4-byte {@code verity_tree} length field before the extension region
     * ({@code uint32(0)} when the tree is elided); omitting it causes {@code parse()} to return
     * {@link AbsentReason#NOT_ADJACENT}.
     *
     * <p>If no trailer is present or any region-level framing check fails in Pass 1 (where
     * unsupported entries also count toward {@link #MAX_EXTENSION_ENTRIES} and
     * {@link #MAX_EXTENSION_REGION_SIZE}), returns an absent {@link ParseResult} with the
     * corresponding {@link AbsentReason}. A missing trailer, a corrupted
     * {@link #EXTENSION_REGION_MAGIC}, or bytes appended after the extension region map to
     * {@link AbsentReason#NO_TRAILER} ({@link ParseResult#isMalformed()} {@code == false});
     * callers that require a V4.2 extension region must therefore reject any
     * {@link ParseResult#isAbsent()} result rather than checking {@link ParseResult#isMalformed()}
     * alone.
     *
     * <p>Once framing is validated, Pass 2 returns a single {@link List} of {@link Entry}
     * instances in file order: entries with an unsupported {@code entry_version} are recorded as
     * header-only {@link UnsupportedEntry} instances with their body skipped unread, while all
     * {@code entry_version == 1} entries are strictly parsed into {@link EntryV1} instances so
     * that every v1 entry in the region is validated (unlike on-device verification, which only
     * parses the entry selected for the device's SDK), throwing {@link IOException} on any
     * malformed v1 body (including {@code minSdkVersion > maxSdkVersion}). Cross-entry semantic
     * rules (such as non-overlapping SDK ranges within a {@code blockId} and signer coverage) are
     * enforced by {@code ApkVerifier}.
     */
    public static ParseResult parse(DataSource idsig, long verityTreeEnd) throws IOException {
        long fileSize = idsig.size();
        if (fileSize < EXTENSION_TRAILER_SIZE) {
            return ParseResult.absent(AbsentReason.NO_TRAILER);
        }

        // The trailer is uint32 entries_size || uint64 magic. Check magic first and do not
        // interpret entries_size unless it matches.
        ByteBuffer trailer =
                idsig.getByteBuffer(fileSize - EXTENSION_TRAILER_SIZE, EXTENSION_TRAILER_SIZE)
                        .order(ByteOrder.LITTLE_ENDIAN);
        long magic = trailer.getLong(4);
        if (magic != EXTENSION_REGION_MAGIC) {
            return ParseResult.absent(AbsentReason.NO_TRAILER);
        }
        // entries_size is an unsigned uint32; widen it so values >= 2^31 are rejected as too
        // large rather than interpreted as negative.
        long entriesSize = Integer.toUnsignedLong(trailer.getInt(0));

        if (entriesSize == 0) {
            return ParseResult.absent(AbsentReason.ZERO_SIZE);
        }
        if (entriesSize > MAX_EXTENSION_REGION_SIZE) {
            return ParseResult.absent(AbsentReason.TOO_LARGE);
        }

        long regionStart = fileSize - EXTENSION_TRAILER_SIZE - entriesSize;
        if (verityTreeEnd < 0 || regionStart != verityTreeEnd) {
            return ParseResult.absent(AbsentReason.NOT_ADJACENT);
        }

        ByteBuffer regionBuf =
                idsig.getByteBuffer(regionStart, (int) entriesSize).order(ByteOrder.LITTLE_ENDIAN);

        // Pass 1: validate all outer entry framing before parsing any entry bodies.
        int entryCount = 0;
        while (regionBuf.hasRemaining()) {
            if (regionBuf.remaining() < 4) {
                return ParseResult.absent(AbsentReason.ENTRY_OVERRUN);
            }
            int entryLen = regionBuf.getInt();
            if (entryLen < 0 || entryLen > regionBuf.remaining()) {
                return ParseResult.absent(AbsentReason.ENTRY_OVERRUN);
            }
            if (entryLen < ENTRY_SELECTION_PREFIX_SIZE) {
                return ParseResult.absent(AbsentReason.ENTRY_TOO_SHORT);
            }
            entryCount++;
            if (entryCount > MAX_EXTENSION_ENTRIES) {
                return ParseResult.absent(AbsentReason.TOO_MANY_ENTRIES);
            }
            regionBuf.position(regionBuf.position() + entryLen);
        }

        // Pass 2: parse entries in file order.
        regionBuf.position(0);
        List<Entry> entries = new ArrayList<>(entryCount);
        while (regionBuf.hasRemaining()) {
            int entryLen = regionBuf.getInt();
            ByteBuffer entryBuf = regionBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
            entryBuf.limit(entryLen);
            regionBuf.position(regionBuf.position() + entryLen);

            int entryVersion = entryBuf.getInt();
            int blockId = entryBuf.getInt();
            int minSdkVersion = entryBuf.getInt();
            int maxSdkVersion = entryBuf.getInt();
            int flags = entryBuf.getInt();

            if (entryVersion != ENTRY_VERSION_1) {
                entries.add(
                        new UnsupportedEntry(
                                entryVersion, blockId, minSdkVersion, maxSdkVersion, flags));
                continue;
            }

            if (entryLen > MAX_EXTENSION_ENTRY_SIZE) {
                throw new IOException(
                        "V4.2 version 1 entry size "
                                + entryLen
                                + " exceeds maximum "
                                + MAX_EXTENSION_ENTRY_SIZE);
            }
            if (entryLen < ENTRY_V1_PREFIX_SIZE) {
                throw new IOException("V4.2 version 1 entry too short: " + entryLen);
            }
            if (minSdkVersion > maxSdkVersion) {
                throw new IOException(
                        "V4.2 version 1 entry minSdkVersion ("
                                + minSdkVersion
                                + ") > maxSdkVersion ("
                                + maxSdkVersion
                                + ")");
            }

            int signerCount = entryBuf.getInt();
            if (signerCount <= 0
                    || signerCount > entryBuf.remaining() / MIN_SIGNING_INFO_WIRE_SIZE) {
                throw new IOException("Invalid V4.2 entry signer_count: " + signerCount);
            }

            List<V4Signature.SigningInfo> signingInfos = new ArrayList<>(signerCount);
            for (int i = 0; i < signerCount; i++) {
                byte[] signingInfoBytes = V4Signature.readBytes(entryBuf);
                ByteBuffer siBuf =
                        ByteBuffer.wrap(signingInfoBytes).order(ByteOrder.LITTLE_ENDIAN);
                V4Signature.SigningInfo signingInfo = V4Signature.SigningInfo.fromByteBuffer(siBuf);
                if (siBuf.hasRemaining()) {
                    throw new IOException(
                            "Leftover bytes in V4.2 SigningInfo: " + siBuf.remaining());
                }
                signingInfos.add(signingInfo);
            }
            if (entryBuf.hasRemaining()) {
                throw new IOException("Leftover bytes in V4.2 entry: " + entryBuf.remaining());
            }

            entries.add(new EntryV1(blockId, minSdkVersion, maxSdkVersion, flags, signingInfos));
        }

        return ParseResult.present(entries);
    }
}
