package com.tool.myclonetool;

import android.content.Context;

import com.android.apksig.ApkSigner;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * On-device APK package renamer, ported from the desktop ApkRenamer sample
 * (which itself follows CloneTest's Axml/ManifestPatch/Signer approach).
 *
 * The manifest package, app-defined permission names, provider authorities,
 * process names and task affinities are changed. Component class names are kept
 * in the original package because classes.dex is not rewritten.
 */
final class ApkRenamer {

    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int RES_XML_TYPE = 0x0003;
    private static final int TYPE_STRING = 0x03;

    private static final String KEYSTORE_ASSET = "clone_key.p12";
    private static final String KEY_ALIAS = "low_flutter";
    private static final char[] KEY_PASSWORD = "android".toCharArray();

    private ApkRenamer() {
    }

    static final class Result {
        final String oldPackage;
        final String newPackage;
        final List<String> changes;

        Result(String oldPackage, String newPackage, List<String> changes) {
            this.oldPackage = oldPackage;
            this.newPackage = newPackage;
            this.changes = changes;
        }
    }

    /**
     * Reads {@code input}, rewrites its manifest, rebuilds the ZIP with proper
     * native-library alignment and signs it into {@code output}.
     *
     * @param expectedOldPackage package name read from the base APK; used as a
     *                           fallback/validation value for split APKs.
     */
    static Result rename(Context context, File input, File output,
                         String expectedOldPackage, String newPackage) throws Exception {
        byte[] manifest = readEntry(input, "AndroidManifest.xml");
        PatchResult patch = patchManifest(manifest, expectedOldPackage, newPackage);

        File parent = output.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        File unsigned = new File(parent, output.getName() + ".unsigned");
        deleteIfExists(unsigned);

        boolean success = false;
        try {
            writeUnsignedApk(input, unsigned, patch.manifest);
            sign(context, unsigned, output);

            String actual = readPackageName(output);
            if (!newPackage.equals(actual)) {
                throw new IllegalStateException("package verification failed: " + actual);
            }
            success = true;
            return new Result(patch.oldPackage, newPackage, patch.changes);
        } finally {
            deleteIfExists(unsigned);
            if (!success) {
                deleteIfExists(output); // on failure, do not leave a broken output
            }
        }
    }

    private static void deleteIfExists(File file) {
        if (file != null && file.exists() && !file.delete()) {
            file.deleteOnExit();
        }
    }

    private static final class PatchResult {
        final byte[] manifest;
        final String oldPackage;
        final List<String> changes;

        PatchResult(byte[] manifest, String oldPackage, List<String> changes) {
            this.manifest = manifest;
            this.oldPackage = oldPackage;
            this.changes = changes;
        }
    }

    // ------------------------------------------------------------------
    // Binary AndroidManifest.xml patching
    // ------------------------------------------------------------------

    private static PatchResult patchManifest(byte[] data, String expectedOldPackage,
                                             String newPackage) throws IOException {
        if (data.length < 8 || u16(data, 0) != RES_XML_TYPE) {
            throw new IllegalArgumentException("AndroidManifest.xml is not binary AXML");
        }

        int poolOffset = u16(data, 2);
        if (u16(data, poolOffset) != RES_STRING_POOL_TYPE) {
            throw new IllegalStateException("first AXML chunk is not a string pool");
        }

        StringPool pool = StringPool.read(data, poolOffset);
        String oldPackage = readPackageName(data, poolOffset, pool.strings);
        if (oldPackage == null) {
            oldPackage = expectedOldPackage;
        }
        if (!oldPackage.equals(expectedOldPackage)) {
            throw new IllegalStateException("manifest package " + oldPackage
                    + " does not match source package " + expectedOldPackage);
        }
        if (oldPackage.equals(newPackage)) {
            throw new IllegalArgumentException("manifest already uses " + newPackage);
        }

        List<String> newStrings = new ArrayList<>(pool.strings);
        LinkedHashMap<Integer, String> replacements = new LinkedHashMap<>();
        LinkedHashMap<Integer, String> originals = new LinkedHashMap<>();
        List<String> changes = new ArrayList<>();
        collectManifestReplacements(data, pool, oldPackage, newPackage,
                newStrings, replacements, originals, changes);

        for (Map.Entry<Integer, String> e : replacements.entrySet()) {
            changes.add(originals.get(e.getKey()) + "  ->  " + e.getValue());
        }

        byte[] newPool = pool.toBytes(newStrings);
        int xmlSize = Math.min(i32(data, 4), data.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream(
                xmlSize - pool.chunkSize + newPool.length);
        out.write(data, 0, poolOffset);
        out.write(newPool, 0, newPool.length);
        out.write(data, poolOffset + pool.chunkSize,
                xmlSize - poolOffset - pool.chunkSize);

        byte[] result = out.toByteArray();
        putI32(result, 4, result.length);
        return new PatchResult(result, oldPackage, changes);
    }

    private static void collectManifestReplacements(
            byte[] data, StringPool pool, String oldPackage, String newPackage,
            List<String> newStrings, Map<Integer, String> replacements,
            Map<Integer, String> originals, List<String> changes) {
        int size = Math.min(i32(data, 4), data.length);
        int pos = pool.chunkOffset + pool.chunkSize;

        while (pos + 8 <= size) {
            int chunkType = u16(data, pos);
            int headerSize = u16(data, pos + 2);
            int chunkSize = i32(data, pos + 4);
            if (chunkSize <= 0 || pos + chunkSize > size) {
                break;
            }
            if (chunkType == RES_XML_START_ELEMENT_TYPE) {
                int ext = pos + headerSize;
                String tag = stringAt(pool.strings, i32(data, ext + 4));
                int attrStart = u16(data, ext + 8);
                int attrSize = u16(data, ext + 10);
                int attrCount = u16(data, ext + 12);

                for (int i = 0; i < attrCount; i++) {
                    int attr = ext + attrStart + i * attrSize;
                    int nsIndex = i32(data, attr);
                    int nameIndex = i32(data, attr + 4);
                    int rawIndex = i32(data, attr + 8);
                    int valueType = data[attr + 15] & 0xFF;
                    int valueData = i32(data, attr + 16);

                    String attrName = stringAt(pool.strings, nameIndex);
                    String ns = nsIndex >= 0 ? stringAt(pool.strings, nsIndex) : null;
                    boolean android = "http://schemas.android.com/apk/res/android".equals(ns);

                    // android:testOnly=true makes PackageManager reject the
                    // clone with INSTALL_FAILED_TEST_ONLY unless the installer
                    // passes INSTALL_ALLOW_TEST. A cloned app is a normal app,
                    // so clear the flag. Boolean values have no string-pool
                    // entry, hence the direct typed-value patch.
                    if (android && "testOnly".equals(attrName)
                            && valueType == 0x12 && valueData != 0) {
                        putI32(data, attr + 16, 0);
                        if (!changes.contains("android:testOnly true  ->  false")) {
                            changes.add("android:testOnly true  ->  false");
                        }
                    }

                    String value = rawIndex >= 0
                            ? stringAt(pool.strings, rawIndex)
                            : (valueType == TYPE_STRING
                                    ? stringAt(pool.strings, valueData) : null);
                    if (attrName == null || value == null) {
                        continue;
                    }

                    String replacement = replacementFor(
                            tag, ns, attrName, value, oldPackage, newPackage);
                    if (replacement == null || replacement.equals(value)) {
                        continue;
                    }
                    if (rawIndex >= 0) {
                        putReplacement(pool.strings, newStrings, replacements,
                                originals, rawIndex, replacement);
                    }
                    if (valueType == TYPE_STRING && valueData >= 0) {
                        putReplacement(pool.strings, newStrings, replacements,
                                originals, valueData, replacement);
                    }
                }
            }
            pos += chunkSize;
        }
    }

    private static void putReplacement(List<String> strings, List<String> newStrings,
                                       Map<Integer, String> replacements,
                                       Map<Integer, String> originals,
                                       int index, String value) {
        if (index < 0 || index >= strings.size()) {
            return;
        }
        String previous = replacements.get(index);
        if (previous != null && !previous.equals(value)) {
            return;
        }
        if (previous == null) {
            originals.put(index, strings.get(index));
            replacements.put(index, value);
        }
        newStrings.set(index, value);
    }

    private static String replacementFor(String tag, String ns, String attrName,
                                         String value, String oldPackage,
                                         String newPackage) {
        boolean android = "http://schemas.android.com/apk/res/android".equals(ns);

        if ("manifest".equals(tag) && ns == null && "package".equals(attrName)) {
            return value.equals(oldPackage) ? newPackage : value;
        }

        if (android && "testOnly".equals(attrName) && "true".equals(value)) {
            return "false";
        }

        if (android && isClassAttribute(tag, attrName)) {
            // Keep component classes in the original package. Expand relative
            // names so they still resolve after the package attribute changes.
            return expandClassName(value, oldPackage);
        }

        if (android && "authorities".equals(attrName) && "provider".equals(tag)) {
            return renameAuthorities(value, oldPackage, newPackage);
        }

        if (android && "name".equals(attrName) && isPermissionTag(tag)) {
            return renamePrefix(value, oldPackage, newPackage);
        }

        if (android && ("process".equals(attrName) || "taskAffinity".equals(attrName))) {
            return value.startsWith(":") ? value : renamePrefix(value, oldPackage, newPackage);
        }

        return null;
    }

    private static boolean isPermissionTag(String tag) {
        return "permission".equals(tag)
                || "permission-tree".equals(tag)
                || "permission-group".equals(tag)
                || "uses-permission".equals(tag)
                || "uses-permission-sdk-23".equals(tag);
    }

    private static boolean isClassAttribute(String tag, String attrName) {
        switch (tag) {
            case "application":
                return "name".equals(attrName)
                        || "backupAgent".equals(attrName)
                        || "manageSpaceActivity".equals(attrName)
                        || "appComponentFactory".equals(attrName)
                        || "zygotePreloadName".equals(attrName);
            case "activity":
                return "name".equals(attrName) || "parentActivityName".equals(attrName);
            case "activity-alias":
                return "name".equals(attrName) || "targetActivity".equals(attrName);
            case "service":
            case "receiver":
            case "provider":
            case "instrumentation":
                return "name".equals(attrName);
            default:
                return false;
        }
    }

    private static String expandClassName(String value, String oldPackage) {
        if (value.startsWith(".")) {
            return oldPackage + value;
        }
        if (value.indexOf('.') < 0 && !value.isEmpty()
                && Character.isUpperCase(value.charAt(0))) {
            return oldPackage + "." + value;
        }
        return value;
    }

    private static String renamePrefix(String value, String oldPackage, String newPackage) {
        if (value.equals(oldPackage)) {
            return newPackage;
        }
        if (value.startsWith(oldPackage + ".") || value.startsWith(oldPackage + ":")) {
            return newPackage + value.substring(oldPackage.length());
        }
        return value;
    }

    private static String renameAuthorities(String value, String oldPackage,
                                            String newPackage) {
        String[] parts = value.split(";", -1);
        boolean changed = false;
        for (int i = 0; i < parts.length; i++) {
            String renamed = renamePrefix(parts[i], oldPackage, newPackage);
            if (!renamed.equals(parts[i])) {
                parts[i] = renamed;
                changed = true;
            }
        }
        return changed ? String.join(";", parts) : value;
    }

    private static String readPackageName(byte[] data, int poolOffset,
                                          List<String> strings) {
        int size = Math.min(i32(data, 4), data.length);
        int pos = poolOffset + i32(data, poolOffset + 4);
        while (pos + 8 <= size) {
            int chunkType = u16(data, pos);
            int headerSize = u16(data, pos + 2);
            int chunkSize = i32(data, pos + 4);
            if (chunkSize <= 0 || pos + chunkSize > size) {
                break;
            }
            if (chunkType == RES_XML_START_ELEMENT_TYPE) {
                int ext = pos + headerSize;
                int nameIndex = i32(data, ext + 4);
                if ("manifest".equals(stringAt(strings, nameIndex))) {
                    int attrStart = u16(data, ext + 8);
                    int attrSize = u16(data, ext + 10);
                    int attrCount = u16(data, ext + 12);
                    for (int i = 0; i < attrCount; i++) {
                        int attr = ext + attrStart + i * attrSize;
                        int nsIndex = i32(data, attr);
                        int attrNameIndex = i32(data, attr + 4);
                        int rawIndex = i32(data, attr + 8);
                        int valueType = data[attr + 15] & 0xFF;
                        int valueData = i32(data, attr + 16);

                        if (nsIndex != -1) {
                            continue;
                        }
                        if (!"package".equals(stringAt(strings, attrNameIndex))) {
                            continue;
                        }
                        if (rawIndex >= 0) {
                            return stringAt(strings, rawIndex);
                        }
                        if (valueType == TYPE_STRING && valueData >= 0) {
                            return stringAt(strings, valueData);
                        }
                    }
                }
            }
            pos += chunkSize;
        }
        return null;
    }

    private static String stringAt(List<String> strings, int index) {
        return index >= 0 && index < strings.size() ? strings.get(index) : null;
    }

    private static final class StringPool {
        int chunkOffset;
        int chunkSize;
        int headerSize;
        int stringCount;
        int styleCount;
        int flags;
        int stringsStart;
        int stylesStart;
        boolean utf8;
        final List<String> strings = new ArrayList<>();
        final List<Integer> styleOffsets = new ArrayList<>();
        byte[] styleData = new byte[0];

        static StringPool read(byte[] d, int offset) {
            StringPool sp = new StringPool();
            sp.chunkOffset = offset;
            sp.headerSize = u16(d, offset + 2);
            sp.chunkSize = i32(d, offset + 4);
            sp.stringCount = i32(d, offset + 8);
            sp.styleCount = i32(d, offset + 12);
            sp.flags = i32(d, offset + 16);
            sp.stringsStart = i32(d, offset + 20);
            sp.stylesStart = i32(d, offset + 24);
            sp.utf8 = (sp.flags & 0x100) != 0;

            if (sp.chunkSize <= 0 || offset + sp.chunkSize > d.length) {
                throw new IllegalStateException("bad string pool size");
            }

            int offsetsBase = offset + sp.headerSize;
            for (int i = 0; i < sp.stringCount; i++) {
                int stringOffset = i32(d, offsetsBase + i * 4);
                sp.strings.add(sp.readString(d, offset + sp.stringsStart + stringOffset));
            }

            int styleOffsetsBase = offsetsBase + sp.stringCount * 4;
            for (int i = 0; i < sp.styleCount; i++) {
                sp.styleOffsets.add(i32(d, styleOffsetsBase + i * 4));
            }
            if (sp.styleCount > 0 && sp.stylesStart > 0) {
                int start = offset + sp.stylesStart;
                int end = offset + sp.chunkSize;
                sp.styleData = new byte[end - start];
                System.arraycopy(d, start, sp.styleData, 0, sp.styleData.length);
            }
            return sp;
        }

        private String readString(byte[] d, int pos) {
            if (utf8) {
                Len8 charLen = readLen8(d, pos);
                Len8 byteLen = readLen8(d, charLen.next);
                return new String(d, byteLen.next, byteLen.length, StandardCharsets.UTF_8);
            }
            int p = pos;
            int len = u16(d, p);
            p += 2;
            if ((len & 0x8000) != 0) {
                len = ((len & 0x7FFF) << 16) | u16(d, p);
                p += 2;
            }
            char[] chars = new char[len];
            for (int i = 0; i < len; i++) {
                chars[i] = (char) u16(d, p + i * 2);
            }
            return new String(chars);
        }

        byte[] toBytes(List<String> newStrings) throws IOException {
            if (newStrings.size() != stringCount) {
                throw new IllegalArgumentException("string count changed");
            }

            ByteArrayOutputStream text = new ByteArrayOutputStream();
            int[] offsets = new int[stringCount];
            for (int i = 0; i < stringCount; i++) {
                offsets[i] = text.size();
                writeString(text, newStrings.get(i));
            }

            int dataLength = text.size();
            int paddedDataLength = (dataLength + 3) & ~3;
            int newStringsStart = headerSize + stringCount * 4 + styleCount * 4;
            int newStylesStart = styleCount > 0 ? newStringsStart + paddedDataLength : 0;
            int newChunkSize = styleCount > 0
                    ? newStylesStart + styleData.length
                    : newStringsStart + paddedDataLength;

            ByteArrayOutputStream out = new ByteArrayOutputStream(newChunkSize);
            writeU16(out, RES_STRING_POOL_TYPE);
            writeU16(out, headerSize);
            writeI32(out, newChunkSize);
            writeI32(out, stringCount);
            writeI32(out, styleCount);
            writeI32(out, flags);
            writeI32(out, newStringsStart);
            writeI32(out, newStylesStart);

            for (int offset : offsets) {
                writeI32(out, offset);
            }
            for (int offset : styleOffsets) {
                writeI32(out, offset);
            }

            byte[] data = text.toByteArray();
            out.write(data, 0, data.length);
            for (int i = data.length; i < paddedDataLength; i++) {
                out.write(0);
            }
            out.write(styleData, 0, styleData.length);

            byte[] result = out.toByteArray();
            if (result.length != newChunkSize) {
                throw new IllegalStateException("string pool size mismatch");
            }
            return result;
        }

        private void writeString(ByteArrayOutputStream out, String s) throws IOException {
            if (utf8) {
                byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
                writeLen8(out, s.length());
                writeLen8(out, bytes.length);
                out.write(bytes, 0, bytes.length);
                out.write(0);
            } else {
                int len = s.length();
                if (len > 0x7FFF) {
                    writeU16(out, ((len >>> 16) & 0x7FFF) | 0x8000);
                    writeU16(out, len & 0xFFFF);
                } else {
                    writeU16(out, len);
                }
                for (int i = 0; i < len; i++) {
                    writeU16(out, s.charAt(i));
                }
                writeU16(out, 0);
            }
        }
    }

    private static final class Len8 {
        final int length;
        final int next;

        Len8(int length, int next) {
            this.length = length;
            this.next = next;
        }
    }

    private static Len8 readLen8(byte[] d, int pos) {
        int b = d[pos] & 0xFF;
        if ((b & 0x80) != 0) {
            return new Len8(((b & 0x7F) << 8) | (d[pos + 1] & 0xFF), pos + 2);
        }
        return new Len8(b, pos + 1);
    }

    private static void writeLen8(ByteArrayOutputStream out, int len) {
        if (len < 0 || len > 0x7FFF) {
            throw new IllegalArgumentException("string too long: " + len);
        }
        if (len > 0x7F) {
            out.write(((len >>> 8) & 0x7F) | 0x80);
            out.write(len & 0xFF);
        } else {
            out.write(len);
        }
    }

    private static String readPackageName(File apk) throws IOException {
        byte[] data = readEntry(apk, "AndroidManifest.xml");
        int poolOffset = u16(data, 2);
        StringPool pool = StringPool.read(data, poolOffset);
        return readPackageName(data, poolOffset, pool.strings);
    }

    // ------------------------------------------------------------------
    // ZIP rebuilding
    // ------------------------------------------------------------------

    private static void writeUnsignedApk(File input, File output, byte[] manifest)
            throws IOException {
        try (ZipFile in = new ZipFile(input);
             OutputStream fileOut = new BufferedOutputStream(
                     new FileOutputStream(output), 1 << 16)) {

            List<CentralEntry> entries = new ArrayList<>();
            long offset = 0;

            Enumeration<? extends ZipEntry> en = in.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                String name = entry.getName();
                if (isOldSignature(name)) {
                    continue;
                }

                byte[] data;
                if ("AndroidManifest.xml".equals(name)) {
                    data = manifest;
                } else {
                    try (InputStream is = in.getInputStream(entry)) {
                        data = readAll(is);
                    }
                }

                boolean stored = entry.getMethod() == ZipEntry.STORED;
                byte[] payload = stored ? data : deflate(data);

                CRC32 crc = new CRC32();
                crc.update(data);

                byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
                int alignment = stored ? alignmentFor(name) : 1;

                long headerStart = offset;
                long dataStartWithoutExtra = headerStart + 30 + nameBytes.length;
                int extraLength = paddingFor(dataStartWithoutExtra, alignment);
                byte[] extra = extraField(extraLength);
                long dataStart = dataStartWithoutExtra + extraLength;
                if (dataStart % alignment != 0) {
                    throw new IllegalStateException("alignment failed for " + name);
                }

                writeLocalHeader(fileOut, entry, nameBytes, extra, payload.length,
                        data.length, crc.getValue(), stored);
                fileOut.write(nameBytes);
                fileOut.write(extra);
                fileOut.write(payload);

                offset = dataStart + payload.length;
                entries.add(new CentralEntry(nameBytes, extra, entry, stored,
                        payload.length, data.length, crc.getValue(), headerStart));
            }

            long centralStart = offset;
            for (CentralEntry e : entries) {
                writeCentralHeader(fileOut, e);
                offset += 46 + e.nameBytes.length + e.extra.length;
            }
            long centralSize = offset - centralStart;

            writeI32(fileOut, 0x06054b50);
            writeU16(fileOut, 0);
            writeU16(fileOut, 0);
            writeU16(fileOut, entries.size());
            writeU16(fileOut, entries.size());
            writeI32(fileOut, (int) centralSize);
            writeI32(fileOut, (int) centralStart);
            writeU16(fileOut, 0);
        }
    }

    private static boolean isOldSignature(String name) {
        if ("META-INF/MANIFEST.MF".equals(name)) {
            return true;
        }
        if (!name.startsWith("META-INF/")) {
            return false;
        }
        if (name.indexOf('/', "META-INF/".length()) >= 0) {
            return false;
        }
        String upper = name.toUpperCase(Locale.ROOT);
        return upper.endsWith(".SF") || upper.endsWith(".RSA")
                || upper.endsWith(".DSA") || upper.endsWith(".EC");
    }

    private static int alignmentFor(String name) {
        return name.endsWith(".so") ? 4096 : 4;
    }

    private static int paddingFor(long dataStart, int alignment) {
        if (alignment <= 1) {
            return 0;
        }
        long rem = dataStart % alignment;
        if (rem == 0) {
            return 0;
        }
        int pad = (int) (alignment - rem);
        if (pad < 4) {
            pad += alignment;
        }
        return pad;
    }

    private static byte[] extraField(int length) {
        if (length == 0) {
            return new byte[0];
        }
        byte[] extra = new byte[length];
        if (length >= 4) {
            int payload = length - 4;
            extra[0] = 0x35;
            extra[1] = (byte) 0xD9;
            extra[2] = (byte) (payload & 0xFF);
            extra[3] = (byte) ((payload >>> 8) & 0xFF);
        }
        return extra;
    }

    private static void writeLocalHeader(OutputStream out, ZipEntry entry,
                                         byte[] nameBytes, byte[] extra,
                                         int compressedSize, int uncompressedSize,
                                         long crc, boolean stored) throws IOException {
        writeI32(out, 0x04034b50);
        writeU16(out, 20);
        writeU16(out, 0x0800);
        writeU16(out, stored ? ZipEntry.STORED : ZipEntry.DEFLATED);
        writeU16(out, dosTime(entry.getTime()));
        writeU16(out, dosDate(entry.getTime()));
        writeI32(out, (int) crc);
        writeI32(out, compressedSize);
        writeI32(out, uncompressedSize);
        writeU16(out, nameBytes.length);
        writeU16(out, extra.length);
    }

    private static void writeCentralHeader(OutputStream out, CentralEntry e)
            throws IOException {
        writeI32(out, 0x02014b50);
        writeU16(out, 0x031E);
        writeU16(out, 20);
        writeU16(out, 0x0800);
        writeU16(out, e.stored ? ZipEntry.STORED : ZipEntry.DEFLATED);
        writeU16(out, dosTime(e.entry.getTime()));
        writeU16(out, dosDate(e.entry.getTime()));
        writeI32(out, (int) e.crc);
        writeI32(out, e.compressedSize);
        writeI32(out, e.uncompressedSize);
        writeU16(out, e.nameBytes.length);
        writeU16(out, e.extra.length);
        writeU16(out, 0);
        writeU16(out, 0);
        writeU16(out, 0);
        writeI32(out, 0);
        writeI32(out, (int) e.localHeaderOffset);

        out.write(e.nameBytes);
        out.write(e.extra);
    }

    private static final class CentralEntry {
        final byte[] nameBytes;
        final byte[] extra;
        final ZipEntry entry;
        final boolean stored;
        final int compressedSize;
        final int uncompressedSize;
        final long crc;
        final long localHeaderOffset;

        CentralEntry(byte[] nameBytes, byte[] extra, ZipEntry entry, boolean stored,
                     int compressedSize, int uncompressedSize, long crc,
                     long localHeaderOffset) {
            this.nameBytes = nameBytes;
            this.extra = extra;
            this.entry = entry;
            this.stored = stored;
            this.compressedSize = compressedSize;
            this.uncompressedSize = uncompressedSize;
            this.crc = crc;
            this.localHeaderOffset = localHeaderOffset;
        }
    }

    private static byte[] deflate(byte[] data) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try {
            deflater.setInput(data);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2 + 64);
            byte[] buffer = new byte[8192];
            while (!deflater.finished()) {
                out.write(buffer, 0, deflater.deflate(buffer));
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static int dosTime(long timeMillis) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(timeMillis >= 0 ? timeMillis : 0);
        return (c.get(java.util.Calendar.HOUR_OF_DAY) << 11)
                | (c.get(java.util.Calendar.MINUTE) << 5)
                | (c.get(java.util.Calendar.SECOND) / 2);
    }

    private static int dosDate(long timeMillis) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(timeMillis >= 0 ? timeMillis : 0);
        return ((c.get(java.util.Calendar.YEAR) - 1980) << 9)
                | ((c.get(java.util.Calendar.MONTH) + 1) << 5)
                | c.get(java.util.Calendar.DAY_OF_MONTH);
    }

    // ------------------------------------------------------------------
    // Signing
    // ------------------------------------------------------------------

    private static void sign(Context context, File input, File output) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream is = context.getAssets().open(KEYSTORE_ASSET)) {
            keyStore.load(is, KEY_PASSWORD);
        }

        PrivateKey key = (PrivateKey) keyStore.getKey(KEY_ALIAS, KEY_PASSWORD);
        if (key == null) {
            throw new IllegalStateException("key alias not found: " + KEY_ALIAS);
        }
        X509Certificate cert = (X509Certificate) keyStore.getCertificate(KEY_ALIAS);
        if (cert == null) {
            throw new IllegalStateException("certificate not found: " + KEY_ALIAS);
        }

        ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder(
                "MYCLONETOOL", key, Collections.singletonList(cert)).build();

        deleteIfExists(output);
        new ApkSigner.Builder(Collections.singletonList(signer))
                .setInputApk(input)
                .setOutputApk(output)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setMinSdkVersion(24)
                .setAlignmentPreserved(true)
                .setLibraryPageAlignmentBytes(4096)
                .build()
                .sign();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static byte[] readEntry(File apk, String name) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) {
                throw new IOException(name + " not found in " + apk);
            }
            try (InputStream is = zip.getInputStream(entry)) {
                return readAll(is);
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1 << 16];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static int u16(byte[] d, int offset) {
        return (d[offset] & 0xFF) | ((d[offset + 1] & 0xFF) << 8);
    }

    private static int i32(byte[] d, int offset) {
        return (d[offset] & 0xFF)
                | ((d[offset + 1] & 0xFF) << 8)
                | ((d[offset + 2] & 0xFF) << 16)
                | ((d[offset + 3] & 0xFF) << 24);
    }

    private static void putI32(byte[] d, int offset, int value) {
        d[offset] = (byte) value;
        d[offset + 1] = (byte) (value >>> 8);
        d[offset + 2] = (byte) (value >>> 16);
        d[offset + 3] = (byte) (value >>> 24);
    }

    private static void writeU16(OutputStream out, int value) throws IOException {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
    }

    private static void writeI32(OutputStream out, int value) throws IOException {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }
}
