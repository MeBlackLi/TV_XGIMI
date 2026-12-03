package com.fongmi.android.tv.giantscreen;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.fongmi.android.tv.setting.PlayerSetting;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 巨幕模式控制器：检测 21:9 片源 -> 调 XGIMI HAL 重算梯形校正 -> 通知界面做画面预补偿。
 *
 * <p>逻辑对齐系统播放器 / 爱奇艺内置的 {@code com.xgimi.giantscreen} SDK：
 * <pre>
 * onVideoSize(ratio >= 2.21)
 *   -> doKeystoneRatio(0) CHECK      // HAL 计算"合法投影区内最大 21:9 四边形"
 *   -> doKeystoneRatio(1) OPEN       // 下发几何校正（墙上 21:9 画面变大）
 *   -> registerLiveMonitor(0)
 * 退出/暂停/比例不符
 *   -> doKeystoneRatio(2) CLOSE
 *   -> unregisterLiveMonitor(0)
 * </pre>
 *
 * <p>画面预补偿：校正后整帧 16:9 framebuffer 会被横向拉伸 21/16≈1.3125，
 * 因此播放器需要先把视频内容"横向压窄"（等价于给播放器加左右/上下 padding），
 * 拉伸后才恢复正确比例。padding 公式与爱奇艺 SDK 一致：
 * <pre>
 *   ratio &gt; 2.33 : padTop = padBottom = W*(1 - (21/9)/ratio)/2
 *   ratio &lt;= 2.33: padLeft = padRight = W*(1 - ratio/(21/9))/2
 * </pre>
 */
public final class GiantScreenController {

    private static final String TAG = "GiantScreen";

    /** 与系统播放器/爱奇艺一致的宽高比阈值 (42/19) */
    public static final float RATIO_THRESHOLD = 2.21f;
    /** 巨幕的目标比例 21:9 */
    public static final float RATIO_TARGET = 2.3333f;

    private static final int STATE_IDLE = 0;
    private static final int STATE_OPENING = 1;
    private static final int STATE_OPENED = 2;
    private static final int STATE_CLOSING = 3;

    private static final long DEBOUNCE_MS = 300L;

    public interface Callback {
        /**
         * @param ratio 片源宽高比
         * @param giant true=已进入巨幕（请给 PlayerView 加 padding 预补偿）
         *              false=已退出巨幕（请恢复原 padding/resizeMode）
         */
        void onGiantScreenScale(float ratio, boolean giant);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "giant-screen");
        t.setDaemon(true);
        return t;
    });
    private final Callback callback;
    private final AtomicBoolean released = new AtomicBoolean();

    private volatile int state = STATE_IDLE;
    private volatile float ratio = 16f / 9f;
    private volatile long lastUpdate;

    public GiantScreenController(Callback callback) {
        this.callback = callback;
        XgimiGiantScreen.setEventSink(this::onNativeEvent);
    }

    public boolean isSupported() {
        return XgimiGiantScreen.isAvailable();
    }

    public boolean isOpened() {
        return state == STATE_OPENED;
    }

    /** 每次播放器 videoSize 变化时调用（par = pixelWidthHeightRatio，一般 1） */
    public void onVideoSize(int width, int height, float par) {
        if (released.get() || !isSupported()) return;
        if (width <= 0 || height <= 0) return;
        float r = width * (par > 0 ? par : 1f) / height;
        long now = System.currentTimeMillis();
        if (now - lastUpdate < DEBOUNCE_MS) return;
        lastUpdate = now;
        Log.i(TAG, "onVideoSize " + width + "x" + height + " ratio=" + r);
        boolean wantGiant = r >= RATIO_THRESHOLD && PlayerSetting.isGiantScreen();
        ratio = r;
        if (wantGiant) requestOpen();
        else requestClose();
    }

    public void onActivityPause() {
        requestClose();
    }

    public void release() {
        if (!released.compareAndSet(false, true)) return;
        state = STATE_CLOSING;
        io.execute(() -> {
            XgimiGiantScreen.doKeystoneRatio(XgimiGiantScreen.OP_CLOSE);
            XgimiGiantScreen.setLiveMonitor(false);
            XgimiGiantScreen.setFocusListenerEnabled(false);
        });
        XgimiGiantScreen.setEventSink(null);
        main.removeCallbacksAndMessages(null);
        io.shutdown();
    }

    // ------------------------------------------------------------------ //

    private void requestOpen() {
        if (state == STATE_OPENING || state == STATE_OPENED) return;
        state = STATE_OPENING;
        io.execute(() -> {
            if (released.get()) return;
            XgimiGiantScreen.setFocusListenerEnabled(true);
            boolean check = XgimiGiantScreen.doKeystoneRatio(XgimiGiantScreen.OP_CHECK);
            Log.i(TAG, "CHECK=" + check);
            if (!check) {
                state = STATE_IDLE;
                XgimiGiantScreen.setFocusListenerEnabled(false);
                return;
            }
            sleep(150);
            if (state != STATE_OPENING) return;   // 期间已被要求关闭
            boolean opened = XgimiGiantScreen.doKeystoneRatio(XgimiGiantScreen.OP_OPEN);
            Log.i(TAG, "OPEN=" + opened);
            if (opened && state == STATE_OPENING) {
                XgimiGiantScreen.setLiveMonitor(true);
                state = STATE_OPENED;
                postScale(true);
            } else if (opened) {
                // 打开过程中收到了关闭请求，立刻回滚
                XgimiGiantScreen.doKeystoneRatio(XgimiGiantScreen.OP_CLOSE);
                XgimiGiantScreen.setLiveMonitor(false);
                state = STATE_IDLE;
                postScale(false);
            } else {
                state = STATE_IDLE;
            }
        });
    }

    private void requestClose() {
        if (state == STATE_IDLE || state == STATE_CLOSING) return;
        state = STATE_CLOSING;
        io.execute(() -> {
            XgimiGiantScreen.doKeystoneRatio(XgimiGiantScreen.OP_CLOSE);
            XgimiGiantScreen.setLiveMonitor(false);
            XgimiGiantScreen.setFocusListenerEnabled(false);
            if (state == STATE_CLOSING) state = STATE_IDLE;
            postScale(false);
        });
    }

    private void onNativeEvent(int action, String value) {
        Log.i(TAG, "native event " + action + " : " + value);
        boolean success = value != null && (value.contains("success") || value.contains("Success"));
        if (action == XgimiGiantScreen.ACTION_OPEN) {
            if (success && state != STATE_OPENED) {
                state = STATE_OPENED;
                postScale(true);
            }
        } else if (action == XgimiGiantScreen.ACTION_CLOSE) {
            if (success && state != STATE_IDLE) {
                state = STATE_IDLE;
                postScale(false);
            }
        }
    }

    private void postScale(boolean giant) {
        main.post(() -> {
            if (released.get() || callback == null) return;
            callback.onGiantScreenScale(ratio, giant);
        });
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /**
     * 计算播放器预补偿 padding（像素）。公式来自爱奇艺 SDK GiantScreenStatePlayer。
     *
     * @param ratio 视频宽高比
     * @param width 播放器/屏幕宽度像素
     */
    public static Rect paddingFor(float ratio, int width) {
        if (ratio <= 0 || width <= 0) return new Rect();
        if (ratio > RATIO_TARGET) {
            int p = (int) (width * (1f - RATIO_TARGET / ratio) / 2f);
            return new Rect(0, p, 0, p);
        } else {
            int p = (int) (width * (1f - ratio / RATIO_TARGET) / 2f);
            return new Rect(p, 0, p, 0);
        }
    }
}
