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
            else incomplete.add(base + (s == null ? " (.sav missing)" : " (.hdr missing)"));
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
            else incomplete.add(base + (s == null ? " (.sav missing)" : " (.hdr missing)"));
        }
        return new Scan(pairs, incomplete);
    }

    static void importPair(ContentResolver cr, Uri tree, Pair pair, File destination) throws IOException {
        if (!destination.isDirectory() && !destination.mkdirs()) throw new IOException("Cannot create save directory");
        copy(cr.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, pair.savId)),
                new File(destination, pair.savName));
        try {
            copy(cr.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, pair.hdrId)),
                    new File(destination, pair.hdrName));
        } catch (IOException e) {
            new File(destination, pair.savName).delete();
            throw e;
        }
    }

    static boolean hasConflictingFiles(ContentResolver cr, Uri tree, Pair pair) throws IOException {
        String treeId = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId);
        String sav = pair.savName.toLowerCase(Locale.ROOT), hdr = pair.hdrName.toLowerCase(Locale.ROOT);
        try (Cursor c = cr.query(children, new String[] {
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null)) {
            if (c == null) throw new IOException("Cannot list destination folder");
            while (c.moveToNext()) {
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(1))) continue;
                String name = c.getString(0).toLowerCase(Locale.ROOT);
                if (name.equals(sav) || name.equals(hdr)) return true;
            }
        }
        return false;
    }

    static void exportPair(ContentResolver cr, Uri tree, Pair pair, File source) throws IOException {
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
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) continue;
                existing.put(c.getString(1).toLowerCase(Locale.ROOT), c.getString(0));
            }
        }
        String savKey = pair.savName.toLowerCase(Locale.ROOT), hdrKey = pair.hdrName.toLowerCase(Locale.ROOT);
        try {
            if (existing.containsKey(savKey)) DocumentsContract.deleteDocument(cr,
                    DocumentsContract.buildDocumentUriUsingTree(tree, existing.get(savKey)));
            if (existing.containsKey(hdrKey)) DocumentsContract.deleteDocument(cr,
                    DocumentsContract.buildDocumentUriUsingTree(tree, existing.get(hdrKey)));
        } catch (Exception e) { throw new IOException("Cannot replace existing save pair", e); }

        Uri savUri = null, hdrUri = null;
        try {
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeId);
            savUri = DocumentsContract.createDocument(cr, parent, "application/octet-stream", pair.savName);
            if (savUri == null) throw new IOException("Cannot create " + pair.savName);
            hdrUri = DocumentsContract.createDocument(cr, parent, "application/octet-stream", pair.hdrName);
            if (hdrUri == null) throw new IOException("Cannot create " + pair.hdrName);
            copy(new FileInputStream(sourceSav), cr.openOutputStream(savUri, "wt"));
            copy(new FileInputStream(sourceHdr), cr.openOutputStream(hdrUri, "wt"));
        } catch (Exception e) {
            if (savUri != null) try { DocumentsContract.deleteDocument(cr, savUri); } catch (Exception ignored) { }
            if (hdrUri != null) try { DocumentsContract.deleteDocument(cr, hdrUri); } catch (Exception ignored) { }
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(e);
        }
    }

    private static void copy(InputStream in, File target) throws IOException {
        if (in == null) throw new IOException("Cannot open source save");
        File part = new File(target.getPath() + ".part");
        try (InputStream src = in; OutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[64 * 1024]; int n;
            while ((n = src.read(buffer)) != -1) out.write(buffer, 0, n);
        }
        if (!part.renameTo(target)) {
            target.delete();
            if (!part.renameTo(target)) throw new IOException("Cannot write " + target.getName());
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        if (in == null || out == null) throw new IOException("Cannot open save file");
        try (InputStream src = in; OutputStream dst = out) {
            byte[] buffer = new byte[64 * 1024]; int n;
            while ((n = src.read(buffer)) != -1) dst.write(buffer, 0, n);
            dst.flush();
        }
    }
}
