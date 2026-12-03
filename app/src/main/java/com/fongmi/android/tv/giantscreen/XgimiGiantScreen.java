package com.fongmi.android.tv.giantscreen;

import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 极米(XGIMI)投影仪「巨幕模式」系统 API 的反射桥。
 *
 * <p>固件把 {@code com.xgimi.api.jar} 放进了 BOOTCLASSPATH
 * （见 /system/init.environ.rc 的 BOOTCLASSPATH），里面有：
 * <ul>
 *     <li>{@code com.xgimi.gmpf.api.DisplayManager#doKeystoneRatio(int)}
 *         —— 0=CHECK, 1=OPEN(21:9), 2=CLOSE(RESTORE), 3=IS_OPEN</li>
 *     <li>{@code com.xgimi.gmpf.api.SystemManager#registerLiveMonitor(int)}
 *         —— featureID 0 = EN_FEATURE_GAINTSCREEN_OPEN</li>
 *     <li>{@code com.xgimi.gmpf.api.ProjectorFocusManager#setProjectorFocusListener(...)}
 *         —— 巨幕过程事件回调（action 604/605/606 + result string）</li>
 * </ul>
 *
 * <p>为了在非极米设备上也能正常跑（TVBox 是通用 APK），这里全部用反射调用，
 * 任何一步失败都只是返回 false，不影响播放。
 */
public final class XgimiGiantScreen {

    private static final String TAG = "XgimiGiantScreen";

    /** doKeystoneRatio 的操作码，见 com.xgimi.gmpf.api.DisplayManager */
    public static final int OP_CHECK = 0;
    public static final int OP_OPEN = 1;
    public static final int OP_CLOSE = 2;
    public static final int OP_IS_OPEN = 3;

    /** 事件 action，对应 HAL 的 projectorFocusEvent.what */
    public static final int ACTION_CHECK = 604;
    public static final int ACTION_OPEN = 605;
    public static final int ACTION_CLOSE = 606;

    public interface EventSink {
        void onGiantScreenEvent(int action, String value);
    }

    private static boolean sInitialized;
    private static boolean sAvailable;
    private static Object sDisplayManager;
    private static Object sSystemManager;
    private static Object sFocusManager;
    private static Object sFocusListener;
    private static Method sDoKeystoneRatio;
    private static Method sRegisterLiveMonitor;
    private static Method sUnregisterLiveMonitor;
    private static Method sSetFocusListener;
    private static volatile EventSink sSink;

    private XgimiGiantScreen() {
    }

    public static void setEventSink(EventSink sink) {
        sSink = sink;
    }

    /** 当前设备是否具备极米巨幕 API（只会探测一次） */
    public static synchronized boolean isAvailable() {
        if (sInitialized) return sAvailable;
        sInitialized = true;
        try {
            Class<?> dm = Class.forName("com.xgimi.gmpf.api.DisplayManager");
            sDisplayManager = dm.getMethod("getInstance").invoke(null);
            sDoKeystoneRatio = dm.getMethod("doKeystoneRatio", int.class);
        } catch (Throwable t) {
            Log.i(TAG, "not a XGIMI device: " + t);
            sAvailable = false;
            return false;
        }
        try {
            Class<?> sm = Class.forName("com.xgimi.gmpf.api.SystemManager");
            sSystemManager = sm.getMethod("getInstance").invoke(null);
            sRegisterLiveMonitor = sm.getMethod("registerLiveMonitor", int.class);
            sUnregisterLiveMonitor = sm.getMethod("unregisterLiveMonitor", int.class);
        } catch (Throwable t) {
            Log.w(TAG, "SystemManager unavailable: " + t);
        }
        try {
            Class<?> fm = Class.forName("com.xgimi.gmpf.api.ProjectorFocusManager");
            Class<?> li = Class.forName("com.xgimi.gmpf.listener.ProjectorFocusListener");
            sFocusManager = fm.getMethod("getInstance").invoke(null);
            sFocusListener = Proxy.newProxyInstance(li.getClassLoader(), new Class<?>[]{li}, new Handler());
            sSetFocusListener = fm.getMethod("setProjectorFocusListener", li);
        } catch (Throwable t) {
            Log.w(TAG, "ProjectorFocusManager unavailable: " + t);
        }
        sAvailable = true;
        Log.i(TAG, "XGIMI giant screen API available, display=" + sDisplayManager);
        return true;
    }

    /** 根方法：0=CHECK 1=OPEN 2=CLOSE 3=IS_OPEN */
    public static boolean doKeystoneRatio(int op) {
        if (!isAvailable() || sDisplayManager == null || sDoKeystoneRatio == null) return false;
        try {
            Object ret = sDoKeystoneRatio.invoke(sDisplayManager, op);
            boolean ok = ret instanceof Boolean && (Boolean) ret;
            Log.i(TAG, "doKeystoneRatio(" + op + ") = " + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "doKeystoneRatio(" + op + ") failed", t);
            return false;
        }
    }

    /** 巨幕期间注册/注销 live monitor（FEATURE id 0 = EN_FEATURE_GAINTSCREEN_OPEN） */
    public static void setLiveMonitor(boolean on) {
        if (!isAvailable() || sSystemManager == null) return;
        try {
            Method m = on ? sRegisterLiveMonitor : sUnregisterLiveMonitor;
            if (m != null) m.invoke(sSystemManager, 0);
        } catch (Throwable t) {
            Log.w(TAG, "setLiveMonitor(" + on + ") failed", t);
        }
    }

    /** 注册/注销镜头事件监听（CHECK/OPEN/CLOSE 的结果从这里回来） */
    public static void setFocusListenerEnabled(boolean enable) {
        if (!isAvailable() || sFocusManager == null || sSetFocusListener == null) return;
        try {
            sSetFocusListener.invoke(sFocusManager, enable ? sFocusListener : null);
        } catch (Throwable t) {
            Log.w(TAG, "setFocusListener(" + enable + ") failed", t);
        }
    }

    private static final class Handler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("onProjectorFocusEvent".equals(name) && args != null && args.length == 2) {
                EventSink sink = sSink;
                if (sink != null && args[0] instanceof Integer) {
                    try {
                        sink.onGiantScreenEvent((Integer) args[0], (String) args[1]);
                    } catch (Throwable ignore) {
                    }
                }
                return true;
            }
            if ("toString".equals(name)) return "XgimiProjectorFocusListener";
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("equals".equals(name)) return proxy == args[0];
            if (method.getReturnType() == boolean.class) return false;
            if (method.getReturnType() == int.class) return 0;
            return null;
        }
    }
}
