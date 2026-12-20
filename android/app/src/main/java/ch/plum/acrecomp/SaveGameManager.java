package ch.plum.acrecomp;

import android.content.ContentResolver;
import android.net.Uri;
import android.database.Cursor;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Import/export of paired Assassin's Creed save files (.sav + .hdr). */
final class SaveGameManager {
    static final class Pair {
        final String base;
        final String savName;
        final String hdrName;
        final String savId;
        final String hdrId;
        Pair(String base, String savName, String hdrName, String savId, String hdrId) {
            this.base = base; this.savName = savName; this.hdrName = hdrName;
            this.savId = savId; this.hdrId = hdrId;
        }
        @Override public String toString() { return base; }
    }
    static final class Scan {
        final List<Pair> pairs;
        final List<String> incomplete;
        Scan(List<Pair> pairs, List<String> incomplete) { this.pairs = pairs; this.incomplete = incomplete; }
    }

    private static final class Entry {
        String name, id;
        Entry(String name, String id) { this.name = name; this.id = id; }
    }

    static File directory(File userDir) {
        return new File(userDir, "Users/Player/AppData/Roaming/Ubisoft/Assassin's Creed/Saved Games");
    }

    static Scan scan(ContentResolver cr, Uri tree) throws IOException {
        String treeId = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId);
        Map<String, Entry> sav = new LinkedHashMap<>(), hdr = new LinkedHashMap<>();
        List<String> incomplete = new ArrayList<>();
        try (Cursor c = cr.query(children, new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null)) {
            if (c == null) throw new IOException("Cannot list selected folder");
            while (c.moveToNext()) {
                String mime = c.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) continue;
                String name = c.getString(1);
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".sav")) sav.put(lower.substring(0, lower.length() - 4),
                        new Entry(name, c.getString(0)));
                else if (lower.endsWith(".hdr")) hdr.put(lower.substring(0, lower.length() - 4),
                        new Entry(name, c.getString(0)));
            }
        }
        List<Pair> pairs = new ArrayList<>();
        java.util.Set<String> bases = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        bases.addAll(sav.keySet()); bases.addAll(hdr.keySet());
        for (String base : bases) {
            Entry s = sav.get(base), h = hdr.get(base);
            if (s != null && h != null) pairs.add(new Pair(base, s.name, h.name, s.id, h.id));
            else incomplete.add(base + (s == null ? " (.sav)" : " (.hdr)"));
        }
        return new Scan(pairs, incomplete);
    }

    static Scan scanLocal(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create save directory");
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("Cannot read save directory");
        Map<String, File> sav = new LinkedHashMap<>(), hdr = new LinkedHashMap<>();
        List<String> incomplete = new ArrayList<>();
        for (File f : files) {
            if (!f.isFile()) continue;
            String n = f.getName(), lower = n.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".sav")) sav.put(lower.substring(0, lower.length() - 4), f);
            else if (lower.endsWith(".hdr")) hdr.put(lower.substring(0, lower.length() - 4), f);
        }
        java.util.Set<String> bases = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        bases.addAll(sav.keySet()); bases.addAll(hdr.keySet());
        List<Pair> pairs = new ArrayList<>();
        for (String base : bases) {
            File s = sav.get(base), h = hdr.get(base);
            if (s != null && h != null) pairs.add(new Pair(base, s.getName(), h.getName(), null, null));
            else incomplete.add(base + (s == null ? " (.sav)" : " (.hdr)"));
        }
        return new Scan(pairs, incomplete);
    }

    static synchronized void importPair(ContentResolver cr, Uri tree, Pair pair,
                                        File destination, boolean replace) throws IOException {
        if (!destination.isDirectory() && !destination.mkdirs()) throw new IOException();
        Path sav = localTarget(destination, pair.savName);
        Path hdr = localTarget(destination, pair.hdrName);
        if (!replace && (Files.exists(sav) || Files.exists(hdr))) throw new ConfirmReplace();
        Path stage = Files.createTempDirectory(destination.toPath(), ".import-");
        Path data = stage.resolve("data"), header = stage.resolve("header");
        try {
            stageFile(cr, tree, pair.savId, data);
            stageFile(cr, tree, pair.hdrId, header);
            installPair(data, header, sav, hdr);
        } finally {
            data.toFile().delete();
            header.toFile().delete();
            stage.toFile().delete(); // Keep a recovery copy if rollback itself failed.
        }
    }

    static final class ConfirmReplace extends IOException { }

    private static Path localTarget(File dir, String name) throws IOException {
        if (name.length() <= 4 || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0)
            throw new IOException();
        File[] files = dir.listFiles();
        if (files == null) throw new IOException();
        File match = null;
        for (File file : files) {
            if (!name.equalsIgnoreCase(file.getName())) continue;
            if (match != null || !file.isFile() || Files.isSymbolicLink(file.toPath()))
                throw new IOException();
            match = file;
        }
        return (match != null ? match : new File(dir, name)).toPath();
    }

    private static void stageFile(ContentResolver cr, Uri tree, String id, Path target) throws IOException {
        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        try (InputStream src = cr.openInputStream(uri);
             FileOutputStream dst = new FileOutputStream(target.toFile())) {
            copy(src, dst);
            dst.getFD().sync();
        }
    }

    // Both new files have already closed successfully. Each move is local to
    // this filesystem. If the header move fails, its old file is untouched.
    static void installPair(Path data, Path header, Path sav, Path hdr) throws IOException {
        Path backup = data.resolveSibling("previous");
        boolean hadData = Files.exists(sav);
        try {
            if (hadData) Files.copy(sav, backup);
            Files.move(data, sav, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            backup.toFile().delete();
            throw failure;
        }
        try {
            Files.move(header, hdr, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            if (hadData) Files.move(backup, sav, StandardCopyOption.ATOMIC_MOVE);
            else Files.delete(sav);
            throw failure;
        }
        backup.toFile().delete();
    }

    static synchronized void exportPair(ContentResolver cr, Uri tree, Pair pair, File source) throws IOException {
        File sourceSav = new File(source, pair.savName), sourceHdr = new File(source, pair.hdrName);
        if (!sourceSav.isFile() || !sourceHdr.isFile()) throw new IOException("Local save pair is incomplete");
        String treeId = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId);
        Map<String, String> existing = new LinkedHashMap<>();
        try (Cursor c = cr.query(children, new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null)) {
            if (c == null) throw new IOException("Cannot list destination folder");
            while (c.moveToNext()) {
                existing.put(c.getString(1).toLowerCase(Locale.ROOT), c.getString(0));
            }
        }
        String savKey = pair.savName.toLowerCase(Locale.ROOT), hdrKey = pair.hdrName.toLowerCase(Locale.ROOT);
        // SAF offers no transaction spanning two documents. Never truncate
        // an existing backup, even if only one half of it is present.
        if (existing.containsKey(savKey) || existing.containsKey(hdrKey)) throw new ExportConflict();

        Uri savUri = null, hdrUri = null;
        try {
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeId);
            savUri = createNew(cr, parent, pair.savName, existing);
            hdrUri = createNew(cr, parent, pair.hdrName, existing);
            exportFile(cr, savUri, sourceSav);
            exportFile(cr, hdrUri, sourceHdr);
        } catch (Exception e) {
            if (savUri != null) try { DocumentsContract.deleteDocument(cr, savUri); } catch (Exception ignored) { }
            if (hdrUri != null) try { DocumentsContract.deleteDocument(cr, hdrUri); } catch (Exception ignored) { }
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(e);
        }
    }

    static final class ExportConflict extends IOException { }

    private static Uri createNew(ContentResolver cr, Uri parent, String name,
                                 Map<String, String> existing) throws IOException {
        Uri uri = DocumentsContract.createDocument(cr, parent, "application/octet-stream", name);
        if (uri == null || existing.containsValue(DocumentsContract.getDocumentId(uri)))
            throw new IOException();
        existing.put(name.toLowerCase(Locale.ROOT), DocumentsContract.getDocumentId(uri));
        return uri;
    }

    private static void exportFile(ContentResolver cr, Uri uri, File source) throws IOException {
        // Reject a provider rename that would make the pair undiscoverable.
        try (Cursor c = cr.query(uri, new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME },
                null, null, null)) {
            if (c == null || !c.moveToNext() || !source.getName().equals(c.getString(0)))
                throw new IOException();
        }
        try (InputStream src = new FileInputStream(source);
             OutputStream dst = cr.openOutputStream(uri, "wt")) {
            copy(src, dst);
        }
    }

    private static void copy(InputStream src, OutputStream dst) throws IOException {
        if (src == null || dst == null) throw new IOException();
        byte[] buffer = new byte[64 * 1024];
        int n = src.read(buffer);
        if (n < 0) throw new IOException();
        do {
            dst.write(buffer, 0, n);
        } while ((n = src.read(buffer)) != -1);
        dst.flush();
    }
}
