package ch.plum.acrecomp;

import android.content.ContentResolver;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Safe installer for user-supplied ARM64 Mesa Turnip/Freedreno driver archives. */
final class DriverInstaller {
    private static final long MAX_TOTAL = 512L * 1024L * 1024L;
    private static final long MAX_ENTRY = 256L * 1024L * 1024L;
    private static final int MAX_ENTRIES = 4096;

    static final class Result {
        final boolean ok;
        final String directory, library, kind, message;
        Result(boolean ok, String directory, String library, String kind, String message) {
            this.ok = ok; this.directory = directory; this.library = library;
            this.kind = kind; this.message = message;
        }
    }

    private DriverInstaller() { }

    static Result install(ContentResolver resolver, Uri uri, File root) {
        File staging = new File(root, ".staging-" + android.os.SystemClock.uptimeMillis());
        File target = new File(root, "driver-" + System.currentTimeMillis());
        try {
            if (!root.exists() && !root.mkdirs()) throw new Exception("Cannot create driver directory");
            if (!staging.mkdirs()) throw new Exception("Cannot create staging directory");
            Set<String> seen = new HashSet<>();
            long total = 0;
            int entries = 0;
            try (InputStream raw = resolver.openInputStream(uri);
                 ZipInputStream zip = new ZipInputStream(raw)) {
                if (raw == null) throw new Exception("Cannot open ZIP");
                ZipEntry entry;
                byte[] buffer = new byte[64 * 1024];
                while ((entry = zip.getNextEntry()) != null) {
                    if (++entries > MAX_ENTRIES) throw new Exception("Too many ZIP entries");
                    String name = entry.getName().replace('\\', '/');
                    if (name.startsWith("/") || name.matches("^[A-Za-z]:.*")) throw new Exception("Absolute ZIP path rejected");
                    while (name.startsWith("./")) name = name.substring(2);
                    if (name.isEmpty() || name.equals(".")) { zip.closeEntry(); continue; }
                    String[] parts = name.split("/");
                    for (String part : parts) if (part.equals("..") || part.isEmpty()) throw new Exception("Unsafe ZIP path: " + name);
                    if (!seen.add(name)) throw new Exception("Duplicate ZIP entry: " + name);
                    File out = new File(staging, name);
                    String canonicalRoot = staging.getCanonicalPath() + File.separator;
                    if (!out.getCanonicalPath().startsWith(canonicalRoot)) throw new Exception("ZIP path escaped destination");
                    if (entry.isDirectory() || name.endsWith("/")) {
                        if (!out.isDirectory() && !out.mkdirs()) throw new Exception("Cannot create directory");
                        zip.closeEntry();
                        continue;
                    }
                    File parent = out.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new Exception("Cannot create directory");
                    long written = 0;
                    try (FileOutputStream file = new FileOutputStream(out)) {
                        int n;
                        while ((n = zip.read(buffer)) != -1) {
                            written += n; total += n;
                            if (written > MAX_ENTRY || total > MAX_TOTAL) throw new Exception("Driver archive exceeds extraction limit");
                            file.write(buffer, 0, n);
                        }
                    }
                    zip.closeEntry();
                }
            }

            File selected = null;
            String selectedName = null;
            for (String candidate : new String[] { "libvulkan_freedreno.so", "libvulkan_turnip.so" }) {
                selected = find(staging, candidate);
                if (selected != null) { selectedName = candidate; break; }
            }
            if (selected == null) throw new Exception("ZIP must contain libvulkan_freedreno.so or libvulkan_turnip.so");
            verifyArm64Elf(selected);
            if (!staging.renameTo(target)) throw new Exception("Cannot finalize driver installation");
            String relative = selected.getAbsolutePath().substring(staging.getAbsolutePath().length());
            if (relative.startsWith(File.separator)) relative = relative.substring(1);
            File installedLibrary = new File(target, relative);
            String kind = selectedName.contains("freedreno") ? "Freedreno" : "Turnip";
            return new Result(true, installedLibrary.getParentFile().getAbsolutePath(), selectedName,
                    kind, kind + " ARM64 driver installed");
        } catch (Exception e) {
            deleteTree(staging);
            deleteTree(target);
            return new Result(false, "", "", "", e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static File find(File dir, String name) {
        File[] children = dir.listFiles();
        if (children == null) return null;
        java.util.Arrays.sort(children, (a, b) -> a.getName().compareTo(b.getName()));
        for (File child : children) {
            if (child.isDirectory()) {
                File found = find(child, name);
                if (found != null) return found;
            } else if (child.getName().equals(name)) return child;
        }
        return null;
    }

    private static void verifyArm64Elf(File file) throws Exception {
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] h = new byte[20];
            int off = 0, n;
            while (off < h.length && (n = in.read(h, off, h.length - off)) > 0) off += n;
            if (off != h.length || h[0] != 0x7f || h[1] != 'E' || h[2] != 'L' || h[3] != 'F'
                    || h[4] != 2 || h[5] != 1 || (h[18] & 0xff) != 183 || (h[19] & 0xff) != 0) {
                throw new Exception("Driver library is not a little-endian ARM64 ELF");
            }
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        // Best effort cleanup; failed staging directories are never selected by the app.
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
