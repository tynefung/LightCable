package com.lightcable.receiver;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 接收端主界面：相机取景 + 逐帧解码 + 重组落盘。 */
public final class MainActivity extends Activity implements CameraEngine.Callback {

    private static final int REQ_PERM = 1001;

    private PreviewView previewView;
    private FrameLayout root;
    private ReticleView reticle;
    private TextView chip;
    private TextView title;
    private TextView fileLine;
    private TextView leftStat;
    private TextView rightStat;
    private TextView diagStat;
    private TextView missingStat;
    private ProgressBar bar;
    private Button btnOpen;

    private final FrameAssembler assembler = new FrameAssembler();
    private final QrScanner scanner = new QrScanner();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private CameraEngine engine;
    private boolean cameraGranted;
    private int rotOffset;
    private volatile boolean completed;
    private volatile Uri savedUri;
    private volatile String savedPath;
    private volatile String savedMime = "";

    private long lastBytes;
    private long lastTimeMs;
    private double speedBytes;
    private long lastUiMs;
    private int lastPercent = -1;
    private volatile long nDecoded;
    private volatile long nDup;
    private volatile long nBad;
    private long lastPreviewMs;

    private float density;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        density = getResources().getDisplayMetrics().density;
        rotOffset = getSharedPreferences("lightcable", MODE_PRIVATE).getInt("rot", 0);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        ensurePermissions();
    }

    /* ---------------- 界面 ---------------- */

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#06090d"));

        previewView = new PreviewView(this, null);
        root.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        reticle = new ReticleView(this, null);
        root.addView(reticle, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部状态胶囊
        chip = new TextView(this);
        chip.setText("扫描中");
        chip.setTextColor(Color.parseColor("#38E1A4"));
        chip.setTextSize(12.5f);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(14), dp(7), dp(14), dp(7));
        chip.setBackground(rounded(999, Color.parseColor("#CC0B1119"), Color.parseColor("#2A3A4C"), 1));
        FrameLayout.LayoutParams chipLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        chipLp.topMargin = dp(34);
        root.addView(chip, chipLp);

        // 预览画面旋正兜底：个别机型传感器方向上报不准，允许手动转正（会记住）
        TextView btnRot = new TextView(this);
        btnRot.setText("⟳ 旋转预览");
        btnRot.setTextColor(Color.parseColor("#C7D6E6"));
        btnRot.setTextSize(12f);
        btnRot.setGravity(Gravity.CENTER);
        btnRot.setPadding(dp(12), dp(6), dp(12), dp(6));
        btnRot.setBackground(rounded(999, Color.parseColor("#CC0B1119"), Color.parseColor("#2A3A4C"), 1));
        btnRot.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { rotatePreview(); }
        });
        FrameLayout.LayoutParams rotLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rotLp.gravity = Gravity.TOP | Gravity.END;
        rotLp.topMargin = dp(34);
        rotLp.rightMargin = dp(14);
        root.addView(btnRot, rotLp);

        // 底部信息卡
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(14));
        card.setBackground(rounded(20, Color.parseColor("#F00E1520"), Color.parseColor("#26374A"), 1));

        title = new TextView(this);
        title.setText("对准屏幕上的动态二维码");
        title.setTextColor(Color.parseColor("#EAF1F8"));
        title.setTextSize(16f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(title);

        fileLine = new TextView(this);
        fileLine.setText("尚未收到文件");
        fileLine.setTextColor(Color.parseColor("#8FA2B7"));
        fileLine.setTextSize(12.5f);
        fileLine.setPadding(0, dp(4), 0, dp(10));
        fileLine.setMaxLines(3);
        card.addView(fileLine);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#38E1A4")));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#1B2734")));
        card.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));

        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setPadding(0, dp(8), 0, dp(12));

        leftStat = new TextView(this);
        leftStat.setText("0 / 0 块");
        leftStat.setTextColor(Color.parseColor("#8FA2B7"));
        leftStat.setTextSize(12f);

        rightStat = new TextView(this);
        rightStat.setText("0.0 KB/s");
        rightStat.setTextColor(Color.parseColor("#5D8FE0"));
        rightStat.setTextSize(12f);
        rightStat.setGravity(Gravity.END);

        LinearLayout.LayoutParams statLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        stats.addView(leftStat, statLp);
        stats.addView(rightStat, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(stats);

        diagStat = new TextView(this);
        diagStat.setText("识别 0 帧 · 去重 0 · 校验失败 0");
        diagStat.setTextColor(Color.parseColor("#63768B"));
        diagStat.setTextSize(11f);
        diagStat.setPadding(0, 0, 0, dp(2));
        card.addView(diagStat);

        // 缺帧提示：点一下可看完整缺帧清单并复制到剪贴板，交给发送端「补发这些帧」
        missingStat = new TextView(this);
        missingStat.setText("缺帧：无");
        missingStat.setTextColor(Color.parseColor("#FFB020"));
        missingStat.setTextSize(11f);
        missingStat.setPadding(0, 0, 0, dp(10));
        missingStat.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showMissingDialog(); }
        });
        card.addView(missingStat);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        Button btnReset = new Button(this);
        btnReset.setText("重置");
        btnReset.setAllCaps(false);
        btnReset.setTextSize(13f);
        btnReset.setTextColor(Color.parseColor("#EAF1F8"));
        btnReset.setBackground(rounded(14, Color.parseColor("#1A2431"), Color.parseColor("#2C3E52"), 1));
        btnReset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { resetSession(); }
        });

        btnOpen = new Button(this);
        btnOpen.setText("打开文件");
        btnOpen.setAllCaps(false);
        btnOpen.setTextSize(13f);
        btnOpen.setTextColor(Color.parseColor("#04140E"));
        btnOpen.setBackground(rounded(14, Color.parseColor("#38E1A4"), 0, 0));
        btnOpen.setVisibility(View.GONE);
        btnOpen.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openSaved(); }
        });

        buttons.addView(btnReset, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        gap.leftMargin = dp(10);
        buttons.addView(btnOpen, gap);
        card.addView(buttons);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.BOTTOM;
        cardLp.leftMargin = dp(14);
        cardLp.rightMargin = dp(14);
        cardLp.bottomMargin = dp(18);
        root.addView(card, cardLp);

        setContentView(root);
    }

    private GradientDrawable rounded(int radiusDp, int fill, int stroke, int strokeWidthDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(radiusDp));
        d.setColor(fill);
        if (strokeWidthDp > 0) d.setStroke(dp(strokeWidthDp), stroke);
        return d;
    }

    private int dp(int v) { return Math.round(v * density); }
    private int dp(float v) { return Math.round(v * density); }

    /* ---------------- 权限 ---------------- */

    private void ensurePermissions() {
        cameraGranted = hasCameraPermission();
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (!cameraGranted) {
                need.add(Manifest.permission.CAMERA);
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P
                    && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERM);
        } else {
            maybeStartCamera();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERM) return;
        for (int i = 0; i < permissions.length; i++) {
            if (Manifest.permission.CAMERA.equals(permissions[i])) {
                cameraGranted = grantResults.length > i
                        && grantResults[i] == PackageManager.PERMISSION_GRANTED;
            }
        }
        if (cameraGranted) {
            maybeStartCamera();
        } else {
            showError("未授予相机权限，无法扫描二维码");
        }
    }

    private boolean hasCameraPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    /* ---------------- 生命周期 ---------------- */

    @Override
    protected void onResume() {
        super.onResume();
        maybeStartCamera();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopCamera();
    }

    private void maybeStartCamera() {
        if (!cameraGranted || engine != null) return;
        engine = new CameraEngine(this, this);
        engine.setExtraRotation(rotOffset);
        engine.start();
    }

    private void rotatePreview() {
        rotOffset = (rotOffset + 90) % 360;
        getSharedPreferences("lightcable", MODE_PRIVATE).edit().putInt("rot", rotOffset).apply();
        if (engine != null) {
            engine.setExtraRotation(rotOffset);
            previewView.setRotationDeg(engine.getRotationDegrees());
        }
        Toast.makeText(this, "预览旋转 " + rotOffset + "°", Toast.LENGTH_SHORT).show();
    }

    private void stopCamera() {
        if (engine != null) {
            engine.stop();
            engine = null;
        }
    }

    /* ---------------- 相机回调（后台线程） ---------------- */

    @Override
    public void onLuma(byte[] data, int width, int height) {
        long now = SystemClock.uptimeMillis();
        CameraEngine eng = engine;
        if (previewView != null && now - lastPreviewMs >= 50) {
            lastPreviewMs = now;
            previewView.submit(data, width, height, eng != null ? eng.getRotationDegrees() : 90);
        }
        String text = scanner.decode(data, width, height);
        if (text == null) return;
        nDecoded++;

        FrameAssembler.Frame frame = FrameAssembler.parse(text);
        if (frame == null) {
            nBad++;
            return;
        }

        if (assembler.hasFile() && frame.fileId != assembler.fileId()) {
            if (completed) {
                assembler.reset();
                completed = false;
                savedUri = null;
                lastBytes = 0;
                lastTimeMs = 0;
                speedBytes = 0;
                lastPercent = -1;
            } else {
                return; // 还在接收另一份文件，忽略新文件
            }
        }
        // 已收完同一份文件时继续扫到的重复帧直接丢弃，保持「接收完成」界面
        if (completed) return;

        int state = assembler.push(frame);
        if (state == FrameAssembler.IGNORE) return;
        if (state == FrameAssembler.DUPLICATE) nDup++;

        if (state == FrameAssembler.COMPLETED) {
            finishTransfer();
        } else {
            publishProgress(false);
        }
    }

    private void finishTransfer() {
        if (assembler.fileSize() > 64L * 1024 * 1024) {
            completed = false;
            showError("文件超过 64MB，请改用其他方式传输");
            return;
        }
        final byte[] out = assembler.assemble();
        if (out == null) return;
        completed = true;
        final String name = assembler.fileName();
        final String mime = assembler.mimeType();
        final long size = out.length;

        try {
            FileSaver.Saved saved = FileSaver.save(this, name, mime, out);
            savedUri = saved.uri;
            savedPath = saved.path;
            savedMime = mime;
            ui.post(new Runnable() {
                @Override public void run() {
                    bar.setProgress(100);
                    title.setText("接收完成");
                    fileLine.setText(name + " · " + human(size) + "\n保存至 " + savedPath);
                    leftStat.setText(assembler.receivedCount() + " / " + assembler.totalCount() + " 块 · 100%");
                    rightStat.setText("已完成");
                    missingStat.setText("缺帧：无");
                    chip.setText("已完成");
                    btnOpen.setVisibility(savedUri != null ? View.VISIBLE : View.GONE);
                    Toast.makeText(MainActivity.this, "已保存到 " + savedPath, Toast.LENGTH_LONG).show();
                }
            });
        } catch (final IOException e) {
            completed = false;
            ui.post(new Runnable() {
                @Override public void run() {
                    title.setText("保存失败");
                    fileLine.setText(e.getMessage() == null ? "写入文件出错" : e.getMessage());
                }
            });
        }
    }

    private void publishProgress(boolean force) {
        long now = System.currentTimeMillis();
        long bytes = assembler.receivedBytes();
        if (lastTimeMs == 0) {
            lastTimeMs = now;
            lastBytes = bytes;
        }
        long dt = now - lastTimeMs;
        if (dt >= 300) {
            speedBytes = (bytes - lastBytes) * 1000.0 / dt;
            lastBytes = bytes;
            lastTimeMs = now;
        }
        final int percent = assembler.totalCount() == 0 ? 0
                : (int) Math.round(assembler.receivedCount() * 100.0 / assembler.totalCount());
        if (!force && now - lastUiMs < 120 && percent == lastPercent) return;
        lastUiMs = now;
        lastPercent = percent;

        final int have = assembler.receivedCount();
        final int total = assembler.totalCount();
        final String name = assembler.fileName();
        final long size = assembler.fileSize();
        final double speed = speedBytes;

        ui.post(new Runnable() {
            @Override public void run() {
                title.setText("正在接收…");
                fileLine.setText((name == null ? "等待文件信息…" : name)
                        + (size > 0 ? " · " + human(size) : ""));
                bar.setProgress(percent);
                leftStat.setText(have + " / " + total + " 块 · " + percent + "%");
                rightStat.setText(String.format(Locale.CHINA, "%.1f KB/s", speed / 1024.0));
                diagStat.setText("识别 " + nDecoded + " 帧 · 去重 " + nDup + " · 校验失败 " + nBad);
                updateMissingUi();
                chip.setText("扫描中");
            }
        });
    }

    private void resetSession() {
        assembler.reset();
        completed = false;
        savedUri = null;
        savedPath = null;
        lastBytes = 0;
        lastTimeMs = 0;
        speedBytes = 0;
        lastPercent = -1;
        nDecoded = 0;
        nDup = 0;
        nBad = 0;
        bar.setProgress(0);
        title.setText("对准屏幕上的动态二维码");
        fileLine.setText("尚未收到文件");
        leftStat.setText("0 / 0 块");
        rightStat.setText("0.0 KB/s");
        diagStat.setText("识别 0 帧 · 去重 0 · 校验失败 0");
        missingStat.setText("缺帧：无");
        chip.setText("扫描中");
        btnOpen.setVisibility(View.GONE);
    }

    /** 更新缺帧提示行（帧序号按用户习惯从 1 开始显示）。 */
    private void updateMissingUi() {
        int[] miss = assembler.missingIndices();
        if (miss.length == 0) {
            missingStat.setText("缺帧：无");
            return;
        }
        StringBuilder sb = new StringBuilder("缺帧（").append(miss.length).append("）: ");
        int show = Math.min(miss.length, 18);
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append(',');
            sb.append(miss[i] + 1);
        }
        if (miss.length > show) sb.append(" …点击查看全部");
        missingStat.setText(sb.toString());
    }

    private void showMissingDialog() {
        int[] miss = assembler.missingIndices();
        if (miss.length == 0) {
            Toast.makeText(this, "当前没有缺帧", Toast.LENGTH_SHORT).show();
            return;
        }
        final StringBuilder list = new StringBuilder();
        for (int i = 0; i < miss.length; i++) {
            if (i > 0) list.append(',');
            list.append(miss[i] + 1);
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("缺失帧（共 " + miss.length + " 帧，序号从 1 开始）")
                .setMessage(list.toString())
                .setPositiveButton("复制帧号", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which) {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(
                                android.content.ClipData.newPlainText("missing", list.toString()));
                        Toast.makeText(MainActivity.this, "已复制，粘贴到发送端「补发指定帧」", Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void openSaved() {
        if (savedUri == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(savedUri, savedMime.isEmpty() ? "application/octet-stream" : savedMime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "没有可以打开该文件的应用", Toast.LENGTH_SHORT).show();
        }
    }

    /* ---------------- 相机错误 ---------------- */

    @Override
    public void onError(String message) {
        showError(message);
    }

    private void showError(final String message) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                chip.setText("相机异常");
                title.setText("相机不可用");
                fileLine.setText(message);
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    private static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.CHINA, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.CHINA, "%.2f MB", bytes / 1048576.0);
        }
        return String.format(Locale.CHINA, "%.2f GB", bytes / 1073741824.0);
    }
}
