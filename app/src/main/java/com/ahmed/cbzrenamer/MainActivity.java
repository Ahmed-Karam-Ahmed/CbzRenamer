package com.ahmed.cbzrenamer;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;
import android.util.SparseBooleanArray;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final int REQ_FILES = 1;
    private static final int REQ_FOLDER = 2;
    private static final int MAX_ITEMS = 5000;
    private static final int MAX_DEPTH = 6;

    // "Name_90d3eb.cbz" -> "Name.cbz" (6 hex chars added by Mihon)
    private static final Pattern SUFFIX =
            Pattern.compile("^(.+)_[0-9a-fA-F]{6}(\\.cbz)$", Pattern.CASE_INSENSITIVE);

    static class Item {
        Uri uri;
        String name;
        String newName;
        String path = "";
        String err;
    }

    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayList<Item> items = new ArrayList<>();
    private final ArrayList<String> labels = new ArrayList<>();
    private ArrayAdapter<String> adapter;

    private TextView tvStatus;
    private ListView lv;
    private ProgressBar pb;
    private Button btnFiles;
    private Button btnFolder;
    private Button btnAll;
    private Button btnRename;
    private boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tvStatus);
        lv = findViewById(R.id.lvItems);
        pb = findViewById(R.id.pbProgress);
        btnFiles = findViewById(R.id.btnFiles);
        btnFolder = findViewById(R.id.btnFolder);
        btnAll = findViewById(R.id.btnAll);
        btnRename = findViewById(R.id.btnRename);

        adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_multiple_choice, labels);
        lv.setAdapter(adapter);
        lv.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);

        btnFiles.setOnClickListener(v -> pickFiles());
        btnFolder.setOnClickListener(v -> pickFolder());
        btnAll.setOnClickListener(v -> toggleAll());
        btnRename.setOnClickListener(v -> renameSelected());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
    }

    // ---------- pickers ----------

    private void pickFiles() {
        if (busy) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_FILES);
        } catch (Exception e) {
            toast("Cannot open picker: " + msgOf(e));
        }
    }

    private void pickFolder() {
        if (busy) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_FOLDER);
        } catch (Exception e) {
            toast("Cannot open picker: " + msgOf(e));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || busy) return;
        if (req == REQ_FILES) {
            loadFiles(data);
        } else if (req == REQ_FOLDER) {
            loadFolder(data);
        }
    }

    // ---------- loading ----------

    private void loadFiles(Intent data) {
        final ArrayList<Uri> uris = new ArrayList<>();
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int k = 0; k < cd.getItemCount(); k++) {
                Uri u = cd.getItemAt(k).getUri();
                if (u != null) uris.add(u);
            }
        }
        if (uris.isEmpty() && data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) {
            toast("Nothing picked");
            return;
        }
        setBusy(true);
        tvStatus.setText("Reading " + uris.size() + " file(s)...");
        exec.execute(() -> {
            try {
                ArrayList<Item> found = new ArrayList<>();
                int skipped = 0;
                for (Uri u : uris) {
                    String nm = queryName(u);
                    String nn = (nm == null) ? null : cleanName(nm);
                    if (nn == null) {
                        skipped++;
                        continue;
                    }
                    Item it = new Item();
                    it.uri = u;
                    it.name = nm;
                    it.newName = nn;
                    found.add(it);
                }
                String st = found.isEmpty()
                        ? "No file with a random suffix found."
                        : "Found " + found.size() + " to rename.";
                if (skipped > 0) st += " Skipped " + skipped + " (no suffix).";
                final String fs = st;
                ui.post(() -> showItems(found, fs));
            } catch (Throwable t) {
                final String m = msgOf(t);
                ui.post(() -> {
                    tvStatus.setText("Error: " + m);
                    setBusy(false);
                });
            }
        });
    }

    private void loadFolder(Intent data) {
        final Uri tree = data.getData();
        if (tree == null) {
            toast("No folder picked");
            return;
        }
        setBusy(true);
        tvStatus.setText("Scanning folder...");
        exec.execute(() -> {
            try {
                ArrayList<Item> found = new ArrayList<>();
                int[] stats = new int[2];
                scanTree(tree, DocumentsContract.getTreeDocumentId(tree),
                        "", found, stats, 0);
                String st = found.isEmpty()
                        ? "No renamable .cbz files found."
                        : "Found " + found.size() + " to rename.";
                if (stats[0] > 0) st += " " + stats[0] + " skipped (name exists).";
                if (stats[1] > 0) st += " " + stats[1] + " folder(s) unreadable.";
                final String fs = st;
                ui.post(() -> showItems(found, fs));
            } catch (Throwable t) {
                final String m = msgOf(t);
                ui.post(() -> {
                    tvStatus.setText("Error: " + m);
                    setBusy(false);
                });
            }
        });
    }

    private void scanTree(Uri tree, String docId, String path,
                          ArrayList<Item> out, int[] stats, int depth) {
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        ArrayList<String[]> entries = new ArrayList<>();
        Cursor c = null;
        try {
            c = getContentResolver().query(kids, new String[]{
                    Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE}, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String nm = c.getString(1);
                    String mt = c.getString(2);
                    if (id != null && nm != null) {
                        entries.add(new String[]{id, nm, mt == null ? "" : mt});
                    }
                }
            }
        } catch (Exception ex) {
            stats[1]++;
        } finally {
            if (c != null) c.close();
        }

        HashSet<String> names = new HashSet<>();
        for (String[] en : entries) names.add(en[1]);

        for (String[] en : entries) {
            if (out.size() >= MAX_ITEMS) return;
            if (Document.MIME_TYPE_DIR.equals(en[2])) {
                if (depth < MAX_DEPTH) {
                    String sub = path.isEmpty() ? en[1] : path + "/" + en[1];
                    scanTree(tree, en[0], sub, out, stats, depth + 1);
                }
                continue;
            }
            String nn = cleanName(en[1]);
            if (nn == null) continue;
            if (names.contains(nn)) {
                stats[0]++;
                continue;
            }
            names.add(nn);
            Item it = new Item();
            it.uri = DocumentsContract.buildDocumentUriUsingTree(tree, en[0]);
            it.name = en[1];
            it.newName = nn;
            it.path = path;
            out.add(it);
        }
    }

    // ---------- renaming ----------

    private void renameSelected() {
        if (busy) return;
        SparseBooleanArray sba = lv.getCheckedItemPositions();
        final ArrayList<Item> todo = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (sba != null && sba.get(i)) todo.add(items.get(i));
        }
        if (todo.isEmpty()) {
            toast("Nothing selected");
            return;
        }
        setBusy(true);
        pb.setIndeterminate(false);
        pb.setMax(todo.size());
        pb.setProgress(0);
        tvStatus.setText("Renaming 0/" + todo.size());

        exec.execute(() -> {
            final ArrayList<Item> failed = new ArrayList<>();
            int ok = 0;
            int odd = 0;
            for (int i = 0; i < todo.size(); i++) {
                Item it = todo.get(i);
                it.err = null;
                try {
                    Uri res = DocumentsContract.renameDocument(
                            getContentResolver(), it.uri, it.newName);
                    if (res == null) throw new Exception("rename failed (null result)");
                    ok++;
                    String got = queryName(res);
                    if (got != null && !got.equals(it.newName)) odd++;
                } catch (Throwable t) {
                    it.err = msgOf(t);
                    failed.add(it);
                }
                final int n = i + 1;
                ui.post(() -> {
                    pb.setProgress(n);
                    tvStatus.setText("Renaming " + n + "/" + todo.size());
                });
            }
            final int fOk = ok;
            final int fOdd = odd;
            ui.post(() -> {
                HashSet<Item> todoSet = new HashSet<>(todo);
                ArrayList<Item> keep = new ArrayList<>();
                for (Item x : items) {
                    if (!todoSet.contains(x) || failed.contains(x)) keep.add(x);
                }
                items.clear();
                items.addAll(keep);
                refreshList(false);
                String s = "Done: " + fOk + " renamed, " + failed.size() + " failed.";
                if (fOdd > 0) {
                    s += " " + fOdd + " saved under another name (name existed).";
                }
                tvStatus.setText(s);
                setBusy(false);
            });
        });
    }

    // ---------- UI helpers ----------

    private void showItems(ArrayList<Item> found, String status) {
        items.clear();
        items.addAll(found);
        refreshList(true);
        tvStatus.setText(status);
        setBusy(false);
    }

    private void refreshList(boolean checkAll) {
        labels.clear();
        for (Item it : items) labels.add(label(it));
        adapter.notifyDataSetChanged();
        lv.clearChoices();
        for (int i = 0; i < items.size(); i++) lv.setItemChecked(i, checkAll);
    }

    private void toggleAll() {
        if (busy || items.isEmpty()) return;
        SparseBooleanArray sba = lv.getCheckedItemPositions();
        int n = 0;
        for (int i = 0; i < items.size(); i++) {
            if (sba != null && sba.get(i)) n++;
        }
        boolean all = (n == items.size());
        for (int i = 0; i < items.size(); i++) lv.setItemChecked(i, !all);
    }

    private void setBusy(boolean b) {
        busy = b;
        btnFiles.setEnabled(!b);
        btnFolder.setEnabled(!b);
        btnAll.setEnabled(!b);
        btnRename.setEnabled(!b);
        lv.setEnabled(!b);
        pb.setVisibility(b ? View.VISIBLE : View.GONE);
        if (b) {
            pb.setIndeterminate(true);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private static String label(Item it) {
        StringBuilder sb = new StringBuilder();
        if (!it.path.isEmpty()) sb.append(it.path).append('/');
        sb.append(it.name).append("\n\u2192 ").append(it.newName);
        if (it.err != null) sb.append("\n\u26A0 ").append(it.err);
        return sb.toString();
    }

    // ---------- utils ----------

    private static String cleanName(String n) {
        Matcher m = SUFFIX.matcher(n);
        return m.matches() ? m.group(1) + m.group(2) : null;
    }

    private static String msgOf(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isEmpty()) return t.getClass().getSimpleName();
        return m;
    }

    private String queryName(Uri u) {
        Cursor c = null;
        try {
            c = getContentResolver().query(u,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ex) {
            // ignore, return null
        } finally {
            if (c != null) c.close();
        }
        return null;
    }
}
