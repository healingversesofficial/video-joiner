package com.kovan.videojoiner;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.RgbMatrix;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

public class MainActivity extends Activity {

    private static final int REQ_GALLERY = 1;
    private static final int REQ_FILES = 2;
    private static final String OUT_FOLDER = "VideoJoiner";
    private static final int ACCENT = 0xFF1E88E5;

    /** One input video and what we know about it. */
    static class VideoItem {
        Uri uri;
        String name = "video";
        long durationUs;
        int width, height, rotation;
        String vMime, aMime;
        int sampleRate, channels;
        boolean hasVideo, hasAudio;
        int bitrate;
        Bitmap thumb;
    }

    interface Progress { void on(float fraction); }

    static final class CancelledException extends Exception {
        CancelledException() { super("Cancelled"); }
    }

    private final ArrayList<VideoItem> items = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private LinearLayout listBox, fadeBox, resultBox;
    private TextView countLabel, statusText;
    private RadioGroup trimGroup, modeGroup;
    private EditText trimSecsEdit, fadeSecsEdit;
    private CheckBox fadeEndsCheck;
    private ProgressBar progressBar;
    private Button joinBtn, trimEachBtn, cancelBtn;
    private int idTrimNone, idTrimFirst, idTrimLast, idTrimBoth, idModeFast, idModeFade;

    private volatile boolean busy;
    private volatile boolean cancelled;
    private Transformer transformer;
    private final ProgressHolder progressHolder = new ProgressHolder();
    private Uri lastResult;
    private long lastProgressPost;

    // ------------------------------------------------------------------ UI

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        buildUi();
        loadSettings();
        refreshList();
        handleShareIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onDestroy() {
        if (transformer != null) {
            try { transformer.cancel(); } catch (Exception ignored) { }
        }
        cancelled = true;
        super.onDestroy();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private LinearLayout.LayoutParams weighted() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        return lp;
    }

    private TextView text(String s, float sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        return t;
    }

    private TextView section(String s) {
        TextView t = text(s, 17);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ACCENT);
        t.setPadding(0, dp(18), 0, dp(4));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private Button smallButton(String s, View.OnClickListener l) {
        Button b = button(s, l);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        return b;
    }

    private int radio(RadioGroup g, String label) {
        RadioButton rb = new RadioButton(this);
        rb.setText(label);
        rb.setTextSize(15);
        int id = View.generateViewId();
        rb.setId(id);
        g.addView(rb);
        return id;
    }

    private EditText numberField(String value) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        e.setText(value);
        e.setSelectAllOnFocus(true);
        e.setMinWidth(dp(80));
        e.setGravity(Gravity.CENTER);
        return e;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = vbox();
        root.setPadding(dp(16), dp(8), dp(16), dp(40));
        scroll.addView(root);
        setContentView(scroll);

        // ---- 1. Videos
        root.addView(section("1.  Videos (joined in this order)"));
        LinearLayout addRow = hbox();
        addRow.addView(button("+ Gallery", v -> pickGallery()), weighted());
        addRow.addView(button("+ Files", v -> pickFiles()), weighted());
        root.addView(addRow);
        LinearLayout orderRow = hbox();
        orderRow.addView(button("Sort A→Z", v -> sortByName()), weighted());
        orderRow.addView(button("Reverse", v -> {
            if (busy) return;
            Collections.reverse(items);
            refreshList();
        }), weighted());
        orderRow.addView(button("Clear", v -> {
            if (busy) return;
            items.clear();
            refreshList();
        }), weighted());
        root.addView(orderRow);
        countLabel = text("", 14);
        countLabel.setPadding(0, dp(6), 0, dp(4));
        root.addView(countLabel);
        listBox = vbox();
        root.addView(listBox);

        // ---- 2. Cut
        root.addView(section("2.  Cut every video"));
        trimGroup = new RadioGroup(this);
        idTrimNone = radio(trimGroup, "Don't cut");
        idTrimFirst = radio(trimGroup, "Cut the FIRST seconds");
        idTrimLast = radio(trimGroup, "Cut the LAST seconds");
        idTrimBoth = radio(trimGroup, "Cut first AND last seconds");
        root.addView(trimGroup);
        LinearLayout secRow = hbox();
        secRow.addView(text("Seconds to cut:  ", 15));
        trimSecsEdit = numberField("2");
        secRow.addView(trimSecsEdit);
        root.addView(secRow);
        TextView cutNote = text("Fast mode cuts at the nearest keyframe (usually within about 1 second). "
                + "Fade / re-encode mode cuts exactly.", 12);
        cutNote.setAlpha(0.7f);
        root.addView(cutNote);

        // ---- 3. Mode
        root.addView(section("3.  Join mode"));
        modeGroup = new RadioGroup(this);
        idModeFast = radio(modeGroup, "⚡ Fast join – no re-encoding (seconds)");
        idModeFade = radio(modeGroup, "🎞 Fade transitions – re-encodes (slower)");
        root.addView(modeGroup);
        fadeBox = vbox();
        fadeBox.setPadding(dp(24), 0, 0, 0);
        LinearLayout fadeRow = hbox();
        fadeRow.addView(text("Fade length (seconds):  ", 15));
        fadeSecsEdit = numberField("0.5");
        fadeRow.addView(fadeSecsEdit);
        fadeBox.addView(fadeRow);
        fadeEndsCheck = new CheckBox(this);
        fadeEndsCheck.setText("Also fade in at the very start and fade out at the very end");
        fadeBox.addView(fadeEndsCheck);
        TextView fadeNote = text("Picture fades through black and the sound fades with it between every clip. "
                + "Set fade length to 0 to re-encode without fades (useful when the videos have different sizes).", 12);
        fadeNote.setAlpha(0.7f);
        fadeBox.addView(fadeNote);
        root.addView(fadeBox);
        modeGroup.setOnCheckedChangeListener((g, id) ->
                fadeBox.setVisibility(id == idModeFade ? View.VISIBLE : View.GONE));

        // ---- 4. Go
        root.addView(section("4.  Export"));
        joinBtn = button("JOIN VIDEOS", v -> onJoin());
        joinBtn.setTextSize(18);
        joinBtn.setTypeface(Typeface.DEFAULT_BOLD);
        joinBtn.setTextColor(0xFFFFFFFF);
        joinBtn.setBackgroundTintList(ColorStateList.valueOf(ACCENT));
        root.addView(joinBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)));
        trimEachBtn = button("✂ Cut each video separately (no joining, no re-encoding)", v -> onTrimEach());
        root.addView(trimEachBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24));
        pLp.setMargins(0, dp(12), 0, 0);
        root.addView(progressBar, pLp);
        statusText = text("Ready.", 15);
        statusText.setPadding(0, dp(4), 0, dp(4));
        root.addView(statusText);

        cancelBtn = button("Cancel", v -> onCancel());
        cancelBtn.setVisibility(View.GONE);
        root.addView(cancelBtn);

        resultBox = hbox();
        resultBox.addView(button("▶ Play result", v -> openResult()), weighted());
        resultBox.addView(button("Share", v -> shareResult()), weighted());
        resultBox.setVisibility(View.GONE);
        root.addView(resultBox);

        TextView foot = text("Saved to: Internal storage / Movies / " + OUT_FOLDER, 12);
        foot.setAlpha(0.6f);
        foot.setPadding(0, dp(16), 0, 0);
        root.addView(foot);
    }

    private void loadSettings() {
        int t = prefs.getInt("trim", 0);
        int[] trimIds = {idTrimNone, idTrimFirst, idTrimLast, idTrimBoth};
        trimGroup.check(trimIds[Math.max(0, Math.min(3, t))]);
        trimSecsEdit.setText(prefs.getString("trimSecs", "2"));
        boolean fade = prefs.getBoolean("fade", false);
        modeGroup.check(fade ? idModeFade : idModeFast);
        fadeBox.setVisibility(fade ? View.VISIBLE : View.GONE);
        fadeSecsEdit.setText(prefs.getString("fadeSecs", "0.5"));
        fadeEndsCheck.setChecked(prefs.getBoolean("fadeEnds", false));
    }

    private void saveSettings() {
        int id = trimGroup.getCheckedRadioButtonId();
        int t = id == idTrimFirst ? 1 : id == idTrimLast ? 2 : id == idTrimBoth ? 3 : 0;
        prefs.edit()
                .putInt("trim", t)
                .putString("trimSecs", trimSecsEdit.getText().toString())
                .putBoolean("fade", modeGroup.getCheckedRadioButtonId() == idModeFade)
                .putString("fadeSecs", fadeSecsEdit.getText().toString())
                .putBoolean("fadeEnds", fadeEndsCheck.isChecked())
                .apply();
    }

    private void refreshList() {
        listBox.removeAllViews();
        long total = 0;
        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            VideoItem it = items.get(i);
            total += it.durationUs;
            LinearLayout row = hbox();
            row.setPadding(0, dp(4), 0, dp(4));
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            if (it.thumb != null) iv.setImageBitmap(it.thumb);
            else iv.setBackgroundColor(0xFF555555);
            row.addView(iv, new LinearLayout.LayoutParams(dp(72), dp(44)));
            String info = (i + 1) + ".  " + it.name + "\n" + fmtDur(it.durationUs) + "  •  "
                    + displayW(it) + "×" + displayH(it) + "  •  " + codecName(it.vMime)
                    + (it.hasAudio ? "" : "  •  no sound");
            TextView tv = text(info, 13);
            tv.setPadding(dp(8), 0, dp(4), 0);
            tv.setMaxLines(3);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(smallButton("▲", v -> move(idx, -1)));
            row.addView(smallButton("▼", v -> move(idx, 1)));
            row.addView(smallButton("✕", v -> {
                if (busy) return;
                items.remove(idx);
                refreshList();
            }));
            listBox.addView(row);
        }
        if (items.isEmpty()) {
            countLabel.setText("No videos yet. Tap + Gallery or + Files.\n"
                    + "Tip: in Samsung Gallery you can also select videos → Share → Video Joiner.");
        } else {
            countLabel.setText(items.size() + " video" + (items.size() == 1 ? "" : "s")
                    + "  •  total " + fmtDur(total));
        }
    }

    private void move(int idx, int dir) {
        if (busy) return;
        int to = idx + dir;
        if (to < 0 || to >= items.size()) return;
        Collections.swap(items, idx, to);
        refreshList();
    }

    private void sortByName() {
        if (busy) return;
        Collections.sort(items, (a, b) -> a.name.compareToIgnoreCase(b.name));
        refreshList();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private void setStatus(String s) {
        if (Looper.myLooper() == Looper.getMainLooper()) statusText.setText(s);
        else ui.post(() -> statusText.setText(s));
    }

    private void postProgress(float f) {
        long now = SystemClock.uptimeMillis();
        if (now - lastProgressPost < 100 && f < 1f) return;
        lastProgressPost = now;
        final int p = Math.round(Math.max(0f, Math.min(1f, f)) * 1000);
        ui.post(() -> progressBar.setProgress(p));
    }

    private void setBusy(boolean b) {
        busy = b;
        cancelled = false;
        joinBtn.setEnabled(!b);
        trimEachBtn.setEnabled(!b);
        cancelBtn.setVisibility(b ? View.VISIBLE : View.GONE);
        if (b) {
            resultBox.setVisibility(View.GONE);
            progressBar.setProgress(0);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void finishOk(Uri result, String msg) {
        setBusy(false);
        progressBar.setProgress(1000);
        statusText.setText(msg);
        lastResult = result;
        resultBox.setVisibility(result != null ? View.VISIBLE : View.GONE);
    }

    private void finishError(Throwable e) {
        setBusy(false);
        if (e instanceof CancelledException) {
            statusText.setText("Cancelled.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        Throwable t = e;
        int depth = 0;
        while (t != null && depth < 4) {
            if (sb.length() > 0) sb.append("\n← ");
            sb.append(t.getClass().getSimpleName());
            if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
            t = t.getCause();
            depth++;
        }
        statusText.setText("Failed.");
        new AlertDialog.Builder(this)
                .setTitle("Something went wrong")
                .setMessage(sb.toString())
                .setPositiveButton("OK", null)
                .show();
    }

    private void onCancel() {
        cancelled = true;
        if (transformer != null) {
            try { transformer.cancel(); } catch (Exception ignored) { }
            transformer = null;
            ui.removeCallbacks(pollTransformer);
            finishError(new CancelledException());
        }
        setStatus("Cancelling…");
    }

    private void openResult() {
        if (lastResult == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(lastResult, "video/mp4");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            toast("No video player found.");
        }
    }

    private void shareResult() {
        if (lastResult == null) return;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("video/mp4");
        i.putExtra(Intent.EXTRA_STREAM, lastResult);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Share video"));
    }

    // ------------------------------------------------------------------ Picking

    private void pickGallery() {
        if (busy) return;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                Intent i = new Intent(MediaStore.ACTION_PICK_IMAGES);
                i.setType("video/*");
                i.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit());
                startActivityForResult(i, REQ_GALLERY);
                return;
            } catch (Exception ignored) { }
        }
        pickFiles();
    }

    private void pickFiles() {
        if (busy) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_FILES);
        } catch (Exception e) {
            toast("No file picker available.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        ArrayList<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        addUris(uris);
    }

    @SuppressWarnings("deprecation")
    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        ArrayList<Uri> uris = new ArrayList<>();
        try {
            if (Intent.ACTION_SEND.equals(intent.getAction())) {
                Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
                ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) uris.addAll(list);
            }
        } catch (Exception ignored) { }
        if (!uris.isEmpty()) {
            intent.setAction(Intent.ACTION_MAIN); // don't add them again on recreate
            addUris(uris);
        }
    }

    private void addUris(List<Uri> uris) {
        if (uris.isEmpty()) return;
        setStatus("Reading " + uris.size() + " video(s)…");
        new Thread(() -> {
            ArrayList<VideoItem> found = new ArrayList<>();
            int failed = 0;
            for (Uri u : uris) {
                try {
                    VideoItem it = probe(u);
                    if (it != null) found.add(it);
                    else failed++;
                } catch (Throwable t) {
                    failed++;
                }
            }
            final int f = failed;
            ui.post(() -> {
                items.addAll(found);
                refreshList();
                setStatus("Added " + found.size() + " video(s)."
                        + (f > 0 ? "  " + f + " file(s) could not be read." : ""));
            });
        }).start();
    }

    private String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                if (s != null) return s;
            }
        } catch (Exception ignored) { }
        String last = uri.getLastPathSegment();
        return last != null ? last : "video";
    }

    private VideoItem probe(Uri uri) throws Exception {
        VideoItem it = new VideoItem();
        it.uri = uri;
        it.name = queryName(uri);
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(this, uri, null);
            for (int t = 0; t < ex.getTrackCount(); t++) {
                MediaFormat f = ex.getTrackFormat(t);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/") && !it.hasVideo) {
                    it.hasVideo = true;
                    it.vMime = mime;
                    it.width = f.getInteger(MediaFormat.KEY_WIDTH);
                    it.height = f.getInteger(MediaFormat.KEY_HEIGHT);
                    if (f.containsKey(MediaFormat.KEY_DURATION)) it.durationUs = Math.max(it.durationUs, f.getLong(MediaFormat.KEY_DURATION));
                    if (f.containsKey(MediaFormat.KEY_ROTATION)) it.rotation = f.getInteger(MediaFormat.KEY_ROTATION);
                } else if (mime.startsWith("audio/") && !it.hasAudio) {
                    it.hasAudio = true;
                    it.aMime = mime;
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) it.sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) it.channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
            }
        } finally {
            ex.release();
        }
        if (!it.hasVideo) return null;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(this, uri);
            String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (r != null) it.rotation = Integer.parseInt(r.trim());
            String b = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
            if (b != null) it.bitrate = (int) Math.min(Integer.MAX_VALUE, Long.parseLong(b.trim()));
            if (it.durationUs <= 0) {
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) it.durationUs = Long.parseLong(d.trim()) * 1000L;
            }
            it.thumb = mmr.getScaledFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dp(144), dp(88));
        } catch (Exception ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) { }
        }
        it.rotation = ((it.rotation % 360) + 360) % 360;
        return it;
    }

    // ------------------------------------------------------------------ Helpers

    private static int displayW(VideoItem it) { return (it.rotation == 90 || it.rotation == 270) ? it.height : it.width; }
    private static int displayH(VideoItem it) { return (it.rotation == 90 || it.rotation == 270) ? it.width : it.height; }

    private static String codecName(String mime) {
        if (mime == null) return "?";
        if (mime.contains("hevc")) return "HEVC";
        if (mime.contains("avc")) return "H.264";
        if (mime.contains("av01")) return "AV1";
        if (mime.contains("vp9")) return "VP9";
        return mime.replace("video/", "");
    }

    private static String fmtDur(long us) {
        long s = Math.round(us / 1_000_000.0);
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, sec);
        return String.format(Locale.US, "%d:%02d", m, sec);
    }

    private float parse(EditText e, float def) {
        try {
            return Float.parseFloat(e.getText().toString().trim().replace(',', '.'));
        } catch (Exception ex) {
            return def;
        }
    }

    private long cutSecondsUs() {
        return (long) (Math.max(0f, parse(trimSecsEdit, 2f)) * 1_000_000L);
    }

    private long cutStartUs() {
        int id = trimGroup.getCheckedRadioButtonId();
        return (id == idTrimFirst || id == idTrimBoth) ? cutSecondsUs() : 0;
    }

    private long cutEndUs() {
        int id = trimGroup.getCheckedRadioButtonId();
        return (id == idTrimLast || id == idTrimBoth) ? cutSecondsUs() : 0;
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private static String baseName(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private boolean checkLengths(List<VideoItem> list, long cutS, long cutE) {
        for (VideoItem it : list) {
            if (it.durationUs - cutS - cutE < 1_000_000L) {
                toast("\"" + it.name + "\" (" + fmtDur(it.durationUs) + ") is too short for this cut.");
                return false;
            }
        }
        return true;
    }

    /** Returns null if all videos can be joined losslessly, otherwise a description of the differences. */
    private static String compatProblems(List<VideoItem> list) {
        VideoItem a = list.get(0);
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (int i = 1; i < list.size() && shown < 5; i++) {
            VideoItem b = list.get(i);
            String why = null;
            if (!eq(a.vMime, b.vMime)) why = codecName(b.vMime) + " vs " + codecName(a.vMime);
            else if (a.width != b.width || a.height != b.height) why = b.width + "×" + b.height + " vs " + a.width + "×" + a.height;
            else if (a.rotation != b.rotation) why = "rotated " + b.rotation + "° vs " + a.rotation + "°";
            else if (a.hasAudio && b.hasAudio && (!eq(a.aMime, b.aMime) || a.sampleRate != b.sampleRate || a.channels != b.channels))
                why = "different sound format";
            if (why != null) {
                sb.append("• ").append(b.name).append(": ").append(why).append('\n');
                shown++;
            }
        }
        return sb.length() == 0 ? null : sb.toString().trim();
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private Uri saveToMovies(File src, String displayName) throws Exception {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
        cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + OUT_FOLDER);
        cv.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = getContentResolver().insert(collection, cv);
        if (uri == null) throw new Exception("Could not create the output file in Movies/" + OUT_FOLDER);
        try (InputStream in = new FileInputStream(src);
             OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new Exception("Could not write the output file");
            byte[] buf = new byte[4 * 1024 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Exception e) {
            try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) { }
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Video.Media.IS_PENDING, 0);
        getContentResolver().update(uri, done, null, null);
        //noinspection ResultOfMethodCallIgnored
        src.delete();
        return uri;
    }

    // ------------------------------------------------------------------ Actions

    private void onJoin() {
        if (busy) return;
        saveSettings();
        if (items.size() < 2) {
            toast("Add at least 2 videos to join. (To cut a single video use the ✂ button.)");
            return;
        }
        final List<VideoItem> list = new ArrayList<>(items);
        final long cutS = cutStartUs(), cutE = cutEndUs();
        if (!checkLengths(list, cutS, cutE)) return;

        if (modeGroup.getCheckedRadioButtonId() == idModeFade) {
            long fadeUs = (long) (Math.max(0f, Math.min(5f, parse(fadeSecsEdit, 0.5f))) * 1_000_000L);
            startReencodeJoin(list, cutS, cutE, fadeUs, fadeEndsCheck.isChecked());
            return;
        }
        String problems = compatProblems(list);
        if (problems == null) {
            startFastJoin(list, cutS, cutE);
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("Videos have different formats")
                    .setMessage(problems + "\n\nFast join only works when every video has the same size, codec and "
                            + "orientation (e.g. filmed with the same camera settings).\n\n"
                            + "Re-encode mode works with any mix of videos.")
                    .setPositiveButton("Re-encode instead", (d, w) -> startReencodeJoin(list, cutS, cutE, 0, false))
                    .setNeutralButton("Try fast anyway", (d, w) -> startFastJoin(list, cutS, cutE))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private void startFastJoin(List<VideoItem> list, long cutS, long cutE) {
        setBusy(true);
        setStatus("Joining " + list.size() + " videos (no re-encoding)…");
        final long t0 = SystemClock.elapsedRealtime();
        new Thread(() -> {
            File tmp = new File(getCacheDir(), "join_tmp.mp4");
            try {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                fastJoin(this, list, cutS, cutE, tmp, f -> postProgress(f * 0.9f), () -> cancelled);
                String name = "Joined_" + stamp() + ".mp4";
                setStatus("Saving…");
                Uri result = saveToMovies(tmp, name);
                postProgress(1f);
                final String msg = String.format(Locale.US, "✓ Done in %.1f s\nSaved: Movies/%s/%s",
                        (SystemClock.elapsedRealtime() - t0) / 1000.0, OUT_FOLDER, name);
                ui.post(() -> finishOk(result, msg));
            } catch (Throwable e) {
                ui.post(() -> finishError(e));
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }).start();
    }

    private void onTrimEach() {
        if (busy) return;
        saveSettings();
        if (items.isEmpty()) {
            toast("Add videos first.");
            return;
        }
        final long cutS = cutStartUs(), cutE = cutEndUs();
        if (cutS == 0 && cutE == 0) {
            toast("Choose what to cut in step 2 first (first / last seconds).");
            return;
        }
        final List<VideoItem> list = new ArrayList<>(items);
        if (!checkLengths(list, cutS, cutE)) return;
        setBusy(true);
        final long t0 = SystemClock.elapsedRealtime();
        new Thread(() -> {
            File tmp = new File(getCacheDir(), "cut_tmp.mp4");
            Uri last = null;
            try {
                int n = list.size();
                for (int i = 0; i < n; i++) {
                    VideoItem it = list.get(i);
                    final int idx = i;
                    setStatus("Cutting " + (i + 1) + " of " + n + ": " + it.name);
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    ArrayList<VideoItem> one = new ArrayList<>();
                    one.add(it);
                    fastJoin(this, one, cutS, cutE, tmp, f -> postProgress((idx + f * 0.9f) / n), () -> cancelled);
                    last = saveToMovies(tmp, baseName(it.name) + "_cut.mp4");
                    postProgress((i + 1f) / n);
                }
                final Uri result = last;
                final String msg = String.format(Locale.US, "✓ Cut %d video(s) in %.1f s\nSaved to Movies/%s (names end with _cut)",
                        n, (SystemClock.elapsedRealtime() - t0) / 1000.0, OUT_FOLDER);
                ui.post(() -> finishOk(n == 1 ? result : null, msg));
            } catch (Throwable e) {
                ui.post(() -> finishError(e));
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }).start();
    }

    // ------------------------------------------------------------------ Fast (lossless) engine

    private static int findTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    private static int readSample(MediaExtractor ex, ByteBuffer[] ref) {
        while (true) {
            try {
                ref[0].clear();
                return ex.readSampleData(ref[0], 0);
            } catch (IllegalArgumentException e) {
                if (ref[0].capacity() >= 256 * 1024 * 1024) throw e;
                ref[0] = ByteBuffer.allocateDirect(ref[0].capacity() * 2);
            }
        }
    }

    /**
     * Copies the compressed samples of every video one after another into a new MP4,
     * shifting timestamps. No decoding or encoding happens, so it is as fast as the storage.
     */
    static void fastJoin(Context ctx, List<VideoItem> list, long cutS, long cutE, File out,
                         Progress prog, BooleanSupplier isCancelled) throws Exception {
        MediaFormat vFmt = null, aFmt = null;
        int maxIn = 0;
        for (VideoItem it : list) {
            MediaExtractor ex = new MediaExtractor();
            try {
                ex.setDataSource(ctx, it.uri, null);
                int vi = findTrack(ex, "video/"), ai = findTrack(ex, "audio/");
                if (vi >= 0) {
                    MediaFormat f = ex.getTrackFormat(vi);
                    if (vFmt == null) vFmt = f;
                    if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxIn = Math.max(maxIn, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                }
                if (ai >= 0) {
                    MediaFormat f = ex.getTrackFormat(ai);
                    if (aFmt == null) aFmt = f;
                    if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxIn = Math.max(maxIn, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                }
            } finally {
                ex.release();
            }
        }
        if (vFmt == null) throw new Exception("No video track found.");

        ByteBuffer[] buf = {ByteBuffer.allocateDirect(Math.max(maxIn, 8 * 1024 * 1024))};
        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            int vTrack = mux.addTrack(vFmt);
            int aTrack = aFmt != null ? mux.addTrack(aFmt) : -1;
            int rot = list.get(0).rotation;
            if (rot == 90 || rot == 180 || rot == 270) mux.setOrientationHint(rot);
            mux.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long totalUs = 0;
            for (VideoItem it : list) totalUs += Math.max(1, it.durationUs - cutS - cutE);
            long doneUs = 0, offset = 0, lastAudioOut = -1;

            for (VideoItem it : list) {
                long endReq = it.durationUs - cutE;
                // ---- video samples
                long base = 0, vMinIn = Long.MAX_VALUE, vMaxIn = Long.MIN_VALUE;
                int vCount = 0;
                MediaExtractor vx = new MediaExtractor();
                try {
                    vx.setDataSource(ctx, it.uri, null);
                    int vi = findTrack(vx, "video/");
                    if (vi < 0) throw new Exception(it.name + ": no video track.");
                    vx.selectTrack(vi);
                    if (cutS > 0) vx.seekTo(cutS, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                    base = vx.getSampleTime();
                    if (base < 0) throw new Exception(it.name + ": could not read the video.");
                    while (true) {
                        if (isCancelled.getAsBoolean()) throw new CancelledException();
                        int size = readSample(vx, buf);
                        if (size < 0) break;
                        long t = vx.getSampleTime();
                        if (cutE > 0 && t >= endReq) break;
                        if (t < base) { vx.advance(); continue; }
                        int flags = (vx.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        info.set(0, size, t - base + offset, flags);
                        mux.writeSampleData(vTrack, buf[0], info);
                        vCount++;
                        if (t < vMinIn) vMinIn = t;
                        if (t > vMaxIn) vMaxIn = t;
                        if ((vCount & 7) == 0) prog.on((doneUs + (t - base)) / (float) totalUs);
                        vx.advance();
                    }
                } finally {
                    vx.release();
                }
                if (vCount == 0) throw new Exception(it.name + ": nothing left after cutting.");
                long frameDur = vCount > 1 ? Math.max(1, (vMaxIn - vMinIn) / (vCount - 1)) : 33_333;
                long vEndIn = vMaxIn + frameDur;
                long vEndOut = offset + (vEndIn - base);

                // ---- audio samples (same time range as the video)
                long aEndOut = offset;
                if (aTrack >= 0) {
                    MediaExtractor ax = new MediaExtractor();
                    try {
                        ax.setDataSource(ctx, it.uri, null);
                        int ai = findTrack(ax, "audio/");
                        if (ai >= 0) {
                            ax.selectTrack(ai);
                            if (base > 0) ax.seekTo(base, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                            long lastT = -1, aDur = 21_333;
                            while (true) {
                                if (isCancelled.getAsBoolean()) throw new CancelledException();
                                int size = readSample(ax, buf);
                                if (size < 0) break;
                                long t = ax.getSampleTime();
                                if (t >= vEndIn) break;
                                if (t < base) { ax.advance(); continue; }
                                long outT = t - base + offset;
                                if (outT <= lastAudioOut) { ax.advance(); continue; }
                                info.set(0, size, outT, MediaCodec.BUFFER_FLAG_KEY_FRAME);
                                mux.writeSampleData(aTrack, buf[0], info);
                                if (lastT >= 0) aDur = Math.max(1, t - lastT);
                                lastT = t;
                                lastAudioOut = outT;
                                aEndOut = outT + aDur;
                                ax.advance();
                            }
                        }
                    } finally {
                        ax.release();
                    }
                }
                offset = Math.max(vEndOut, aEndOut);
                doneUs += Math.max(1, it.durationUs - cutS - cutE);
                prog.on(Math.min(1f, doneUs / (float) totalUs));
            }
            mux.stop();
        } finally {
            try { mux.release(); } catch (Exception ignored) { }
        }
    }

    // ------------------------------------------------------------------ Re-encode / fade engine (Media3 Transformer)

    private final Runnable pollTransformer = new Runnable() {
        @Override
        public void run() {
            if (transformer == null) return;
            int state = transformer.getProgress(progressHolder);
            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                progressBar.setProgress(Math.round(progressHolder.progress * 9.5f));
                statusText.setText("Re-encoding… " + progressHolder.progress + "%");
            }
            ui.postDelayed(this, 500);
        }
    };

    private void startReencodeJoin(List<VideoItem> list, long cutS, long cutE, long fadeUs, boolean fadeEnds) {
        setBusy(true);
        setStatus(fadeUs > 0 ? "Joining with fade transitions (re-encoding)…" : "Joining (re-encoding)…");
        final long t0 = SystemClock.elapsedRealtime();
        final File tmp = new File(getCacheDir(), "fade_tmp.mp4");
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        try {
            VideoItem first = list.get(0);
            boolean sameSize = true;
            int bitrate = 0;
            for (VideoItem it : list) {
                if (displayW(it) != displayW(first) || displayH(it) != displayH(first)) sameSize = false;
                bitrate = Math.max(bitrate, it.bitrate);
            }
            int n = list.size();
            ArrayList<EditedMediaItem> edited = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                VideoItem it = list.get(i);
                long start = cutS, end = it.durationUs - cutE;
                MediaItem.Builder mb = new MediaItem.Builder().setUri(it.uri);
                if (cutS > 0 || cutE > 0) {
                    mb.setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(start / 1000)
                            .setEndPositionMs(end / 1000)
                            .build());
                }
                long clipDur = end - start;
                long f = Math.min(fadeUs, clipDur / 2);
                boolean fadeIn = f > 0 && (i > 0 || fadeEnds);
                boolean fadeOut = f > 0 && (i < n - 1 || fadeEnds);

                ArrayList<Effect> videoEffects = new ArrayList<>();
                if (!sameSize) {
                    videoEffects.add(Presentation.createForWidthAndHeight(
                            displayW(first), displayH(first), Presentation.LAYOUT_SCALE_TO_FIT));
                }
                videoEffects.add(new FadeMatrix(f, clipDur, fadeIn, fadeOut));
                ArrayList<AudioProcessor> audioEffects = new ArrayList<>();
                if (it.hasAudio && (fadeIn || fadeOut)) audioEffects.add(new FadeAudio(f, clipDur, fadeIn, fadeOut));

                edited.add(new EditedMediaItem.Builder(mb.build())
                        .setEffects(new Effects(audioEffects, videoEffects))
                        .build());
            }
            Composition composition = new Composition.Builder(new EditedMediaItemSequence(edited)).build();

            Transformer.Builder tb = new Transformer.Builder(this)
                    .addListener(new Transformer.Listener() {
                        @Override
                        public void onCompleted(Composition c, ExportResult r) {
                            transformer = null;
                            ui.removeCallbacks(pollTransformer);
                            setStatus("Saving…");
                            new Thread(() -> {
                                try {
                                    String name = (fadeUs > 0 ? "Joined_Fade_" : "Joined_") + stamp() + ".mp4";
                                    Uri result = saveToMovies(tmp, name);
                                    final String msg = String.format(Locale.US, "✓ Done in %.1f s\nSaved: Movies/%s/%s",
                                            (SystemClock.elapsedRealtime() - t0) / 1000.0, OUT_FOLDER, name);
                                    ui.post(() -> finishOk(result, msg));
                                } catch (Throwable e) {
                                    ui.post(() -> finishError(e));
                                }
                            }).start();
                        }

                        @Override
                        public void onError(Composition c, ExportResult r, ExportException e) {
                            transformer = null;
                            ui.removeCallbacks(pollTransformer);
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                            finishError(e);
                        }
                    });
            if (bitrate > 0) {
                tb.setEncoderFactory(new DefaultEncoderFactory.Builder(this)
                        .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                        .build());
            }
            transformer = tb.build();
            transformer.start(composition, tmp.getAbsolutePath());
            ui.postDelayed(pollTransformer, 500);
        } catch (Throwable e) {
            transformer = null;
            finishError(e);
        }
    }

    /** Fades the picture to/from black. Works on the clip's own timeline. */
    static final class FadeMatrix implements RgbMatrix {
        private final long fadeUs, durUs;
        private final boolean fadeIn, fadeOut;
        private long base = -1;

        FadeMatrix(long fadeUs, long durUs, boolean fadeIn, boolean fadeOut) {
            this.fadeUs = fadeUs;
            this.durUs = durUs;
            this.fadeIn = fadeIn;
            this.fadeOut = fadeOut;
        }

        @Override
        public float[] getMatrix(long presentationTimeUs, boolean useHdr) {
            if (base < 0 || presentationTimeUs < base) base = presentationTimeUs;
            long t = presentationTimeUs - base;
            float g = 1f;
            if (fadeUs > 0) {
                if (fadeIn && t < fadeUs) g = Math.min(g, t / (float) fadeUs);
                if (fadeOut && t > durUs - fadeUs) g = Math.min(g, (durUs - t) / (float) fadeUs);
            }
            g = Math.max(0f, Math.min(1f, g));
            return new float[]{
                    g, 0, 0, 0,
                    0, g, 0, 0,
                    0, 0, g, 0,
                    0, 0, 0, 1};
        }
    }

    /** Fades the sound in/out together with the picture. */
    static final class FadeAudio extends BaseAudioProcessor {
        private final long fadeUs, durUs;
        private final boolean fadeIn, fadeOut;
        private int sampleRate, channels, encoding;
        private long frames;

        FadeAudio(long fadeUs, long durUs, boolean fadeIn, boolean fadeOut) {
            this.fadeUs = fadeUs;
            this.durUs = durUs;
            this.fadeIn = fadeIn;
            this.fadeOut = fadeOut;
        }

        @Override
        protected AudioProcessor.AudioFormat onConfigure(AudioProcessor.AudioFormat in)
                throws AudioProcessor.UnhandledAudioFormatException {
            if (in.encoding != C.ENCODING_PCM_16BIT && in.encoding != C.ENCODING_PCM_FLOAT) {
                throw new AudioProcessor.UnhandledAudioFormatException(in);
            }
            sampleRate = in.sampleRate;
            channels = in.channelCount;
            encoding = in.encoding;
            return in;
        }

        private float gain(long tUs) {
            float g = 1f;
            if (fadeIn && tUs < fadeUs) g = Math.min(g, tUs / (float) fadeUs);
            if (fadeOut && tUs > durUs - fadeUs) g = Math.min(g, (durUs - tUs) / (float) fadeUs);
            return Math.max(0f, Math.min(1f, g));
        }

        @Override
        public void queueInput(ByteBuffer input) {
            int remaining = input.remaining();
            if (remaining == 0) return;
            ByteBuffer out = replaceOutputBuffer(remaining);
            input.order(ByteOrder.nativeOrder());
            boolean pcm16 = encoding == C.ENCODING_PCM_16BIT;
            int frameBytes = (pcm16 ? 2 : 4) * Math.max(1, channels);
            while (input.remaining() >= frameBytes) {
                float g = gain(frames * 1_000_000L / Math.max(1, sampleRate));
                for (int c = 0; c < channels; c++) {
                    if (pcm16) out.putShort((short) Math.round(input.getShort() * g));
                    else out.putFloat(input.getFloat() * g);
                }
                frames++;
            }
            input.position(input.limit());
            out.flip();
        }

        @Override
        protected void onFlush() {
            frames = 0;
        }

        @Override
        protected void onReset() {
            frames = 0;
        }
    }
}
