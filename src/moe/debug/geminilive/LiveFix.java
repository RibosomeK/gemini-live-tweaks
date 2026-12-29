package moe.debug.geminilive;

import android.app.Activity;
import android.app.AndroidAppHelper;
import android.app.KeyguardManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Gemini Live tweaks for the Google app (GSA), scoped to
 * com.google.android.googlequicksearchbox only.
 *
 * - Locked Live: fake the keyguard-dismiss callback for GSA's lockscreen
 *   AuthenticationActivity and briefly treat the keyguard as dismissed.
 * - Default Live: launch the Live MainActivity directly when a hotword wake
 *   fires (both outside Gemini via FloatyActivity and while already inside
 *   Gemini's MainActivity).
 * - Auto exit: close the entire Gemini task when LiveService stops (via
 *   stopForeground, stopSelf, or onDestroy — covering voice keywords like
 *   "再见" / "停止对话" / "goodbye" / "end session" as well as the X button,
 *   including across GSA processes).
 *
 * All lock-screen handling is gated by the "锁屏进入 Live" switch. With it
 * off, a locked hotword wake stays on the native, unlock-requiring path even
 * when "默认进入 Live" is on.
 *
 * Settings are stored in the module app and exposed by SettingsProvider.
 * Features default to enabled when the setting is missing.
 */
public final class LiveFix implements IXposedHookLoadPackage {
    private static final String TAG = "[GeminiLiveTweaks] ";
    private static final String TARGET_PKG = "com.google.android.googlequicksearchbox";

    private static final String MAIN_ACTIVITY =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.main.MainActivity";
    private static final String FLOATY_ACTIVITY =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.ui.floaty.activity.FloatyActivity";
    private static final String AUTH_ACTIVITY =
            "com.google.android.apps.search.assistant.surfaces.voice.lockscreen.keyguard"
                    + ".authenticationactivity.AuthenticationActivity";
    private static final String LIVE_SERVICE =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.ui"
                    + ".conversationmode.service.LiveService";
    private static final String ROUTER_ARGS_CONVERSATION_MODE =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.routing"
                    + ".RobinRouterArgs$FullScreen$ConversationMode";

    private static final String ACTION_HOTWORD_WAKE = "moe.debug.geminilive.ACTION_HOTWORD_WAKE";
    private static final String ACTION_LIVE_STARTED = "moe.debug.geminilive.ACTION_LIVE_STARTED";
    private static final String ACTION_LIVE_ENDED = "moe.debug.geminilive.ACTION_LIVE_ENDED";
    private static final String EXTRA_REASON = "reason";

    private static final int SHOW_SOURCE_ASSIST_GESTURE = 4;
    private static final int SHOW_SOURCE_APPLICATION = 8;
    private static final int SHOW_SOURCE_PUSH_TO_TALK = 32;

    private static final long SPOOF_MS = 10000L;
    private static final long CONFIG_REFRESH_MS = 1000L;
    private static final long AUTO_LIVE_DEBOUNCE_MS = 1500L;
    private static final long HOTWORD_BROADCAST_DEBOUNCE_MS = 800L;
    private static final long MIN_LIVE_DURATION_MS = 1000L;

    private static volatile long spoofUntil = 0L;
    private static volatile long liveStartedAt = 0L;
    private static volatile long lastAutoLiveAt = 0L;
    private static volatile long lastHotwordBroadcastAt = 0L;
    private static volatile boolean liveServiceRunning = false;
    private static volatile boolean exitScheduled = false;
    private static volatile ClassLoader gsaLoader;

    private static volatile String lastLocale = null;
    private static volatile int lastAccountId = -1;

    private static final List<WeakReference<Activity>> trackedActivities = new ArrayList<>();
    private static final WeakHashMap<Activity, BroadcastReceiver> hotwordReceivers =
            new WeakHashMap<>();
    private static volatile boolean stateReceiverRegistered = false;

    private static volatile long configCheckedAt = 0L;
    private static volatile boolean cfgDefaultLive = true;
    private static volatile boolean cfgAutoAuth = true;
    private static volatile boolean cfgAutoExit = true;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName)) {
            return;
        }
        gsaLoader = lp.classLoader;
        hookActivities(lp.classLoader);
        hookKeyguard(lp.classLoader);
        hookLiveService(lp.classLoader);
        hookConversationModeLogs(lp.classLoader);
        hookVoiceInteraction(lp.classLoader);
        XposedBridge.log(TAG + "active in " + lp.processName);
    }

    private static void hookActivities(ClassLoader cl) {
        try {
            Class<?> activityClass = XposedHelpers.findClass("android.app.Activity", cl);

            XposedBridge.hookAllMethods(activityClass, "onCreate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        if (!activity.getClass().getName().contains(MAIN_ACTIVITY)) {
                            return;
                        }
                        if (!isConversationModeIntent(activity.getIntent())) {
                            return;
                        }
                        if (!autoAuthEnabled()) {
                            return;
                        }
                        spoofUntil = SystemClock.uptimeMillis() + SPOOF_MS;
                        setShowWhenLocked(activity);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "early showWhenLocked failed: " + t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        String name = activity.getClass().getName();
                        Intent intent = activity.getIntent();
                        cacheIntentMetadata(intent);

                        if (name.contains(MAIN_ACTIVITY)) {
                            trackActivity(activity);
                            ensureStateReceiverRegistered(activity.getApplicationContext());
                            exitScheduled = false;
                            maybeShowOverKeyguard(activity, intent);
                        } else if (name.contains(FLOATY_ACTIVITY)) {
                            ensureStateReceiverRegistered(activity.getApplicationContext());
                            maybeAutoLive(activity, intent);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "onCreate handling failed: " + t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onNewIntent", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        String name = activity.getClass().getName();
                        Intent intent = param.args.length > 0 && param.args[0] instanceof Intent
                                ? (Intent) param.args[0] : activity.getIntent();
                        cacheIntentMetadata(intent);

                        if (name.contains(MAIN_ACTIVITY)) {
                            trackActivity(activity);
                            if (isConversationModeIntent(intent)) {
                                exitScheduled = false;
                                maybeShowOverKeyguard(activity, intent);
                            } else if (defaultLiveEnabled()
                                    && !isLiveSessionRunning()
                                    && isHotwordMainIntent(intent)) {
                                launchLiveFromMain(activity, intent, "main-onNewIntent");
                            }
                        } else if (name.contains(FLOATY_ACTIVITY)) {
                            maybeAutoLive(activity, intent);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "onNewIntent handling failed: " + t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        if (!activity.getClass().getName().contains(MAIN_ACTIVITY)) {
                            return;
                        }
                        trackActivity(activity);
                        ensureStateReceiverRegistered(activity.getApplicationContext());
                        registerHotwordReceiver(activity);
                        Intent intent = activity.getIntent();
                        cacheIntentMetadata(intent);
                        maybeShowOverKeyguard(activity, intent);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "onResume handling failed: " + t);
                    }
                }
            });

            XposedBridge.hookAllMethods(activityClass, "onPause", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = (Activity) param.thisObject;
                        if (activity.getClass().getName().contains(MAIN_ACTIVITY)) {
                            unregisterHotwordReceiver(activity);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "onPause handling failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "activity hooks failed: " + t);
        }
    }

    /**
     * Hooks VoiceInteractionService.showSession and VoiceInteractionSession.doShow/onShow
     * (in GSA's :interactor process) so that when "Hey Google" is spoken while Gemini's
     * MainActivity is already in the foreground (where GSA would normally trigger in-app
     * speech-to-text instead of launching FloatyActivity), we notify MainActivity to
     * enter Live mode directly.
     */
    private static void hookVoiceInteraction(ClassLoader cl) {
        try {
            Class<?> visClass = XposedHelpers.findClassIfExists(
                    "android.service.voice.VoiceInteractionService", cl);
            if (visClass != null) {
                XposedBridge.hookAllMethods(visClass, "showSession", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!defaultLiveEnabled()) {
                                return;
                            }
                            Context ctx = param.thisObject instanceof Context
                                    ? (Context) param.thisObject
                                    : AndroidAppHelper.currentApplication();
                            sendHotwordWakeBroadcast(ctx, "showSession");
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "showSession hook failed: " + t);
                        }
                    }
                });
            }

            Class<?> sessionClass = XposedHelpers.findClassIfExists(
                    "android.service.voice.VoiceInteractionSession", cl);
            if (sessionClass != null) {
                XC_MethodHook showHook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!defaultLiveEnabled()) {
                                return;
                            }
                            Bundle args = param.args.length > 0 && param.args[0] instanceof Bundle
                                    ? (Bundle) param.args[0] : null;
                            int showFlags = param.args.length > 1 && param.args[1] instanceof Integer
                                    ? (Integer) param.args[1] : 0;
                            if (!isHotwordShow(args, showFlags)) {
                                return;
                            }
                            Context ctx = null;
                            try {
                                Object c = XposedHelpers.callMethod(param.thisObject, "getContext");
                                if (c instanceof Context) {
                                    ctx = (Context) c;
                                }
                            } catch (Throwable ignored) {
                            }
                            if (ctx == null) {
                                ctx = AndroidAppHelper.currentApplication();
                            }
                            sendHotwordWakeBroadcast(ctx, "sessionShow:" + showFlags);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "session show hook failed: " + t);
                        }
                    }
                };
                XposedBridge.hookAllMethods(sessionClass, "doShow", showHook);
                XposedBridge.hookAllMethods(sessionClass, "onShow", showHook);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "voice interaction hooks failed: " + t);
        }
    }

    private static boolean isHotwordShow(Bundle args, int showFlags) {
        if (args != null) {
            try {
                if (args.getInt("triggerType", -1) == 3) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return (showFlags & SHOW_SOURCE_APPLICATION) != 0
                && (showFlags & SHOW_SOURCE_ASSIST_GESTURE) == 0
                && (showFlags & SHOW_SOURCE_PUSH_TO_TALK) == 0;
    }

    private static void sendHotwordWakeBroadcast(Context ctx, String source) {
        if (ctx == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastHotwordBroadcastAt < HOTWORD_BROADCAST_DEBOUNCE_MS) {
            return;
        }
        lastHotwordBroadcastAt = now;
        try {
            Intent intent = new Intent(ACTION_HOTWORD_WAKE);
            intent.setPackage(TARGET_PKG);
            intent.putExtra(EXTRA_REASON, source);
            ctx.sendBroadcast(intent);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hotword wake broadcast failed: " + t);
        }
    }

    private static void registerHotwordReceiver(final Activity activity) {
        synchronized (hotwordReceivers) {
            if (hotwordReceivers.containsKey(activity)) {
                return;
            }
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || !ACTION_HOTWORD_WAKE.equals(intent.getAction())) {
                        return;
                    }
                    if (!defaultLiveEnabled() || isLiveSessionRunning()) {
                        return;
                    }
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    if (!autoAuthEnabled() && isLocked(activity)) {
                        return;
                    }
                    String reason = intent.getStringExtra(EXTRA_REASON);
                    launchLiveFromMain(activity, activity.getIntent(),
                            "in-app-hotword:" + reason);
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_HOTWORD_WAKE);
            registerLocalReceiver(activity, receiver, filter);
            hotwordReceivers.put(activity, receiver);
        }
    }

    private static void unregisterHotwordReceiver(Activity activity) {
        synchronized (hotwordReceivers) {
            BroadcastReceiver receiver = hotwordReceivers.remove(activity);
            if (receiver != null) {
                try {
                    activity.unregisterReceiver(receiver);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void ensureStateReceiverRegistered(Context appContext) {
        if (stateReceiverRegistered || appContext == null) {
            return;
        }
        synchronized (LiveFix.class) {
            if (stateReceiverRegistered) {
                return;
            }
            try {
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        if (intent == null) {
                            return;
                        }
                        String action = intent.getAction();
                        if (ACTION_LIVE_STARTED.equals(action)) {
                            liveServiceRunning = true;
                            liveStartedAt = SystemClock.uptimeMillis();
                            exitScheduled = false;
                        } else if (ACTION_LIVE_ENDED.equals(action)) {
                            liveServiceRunning = false;
                            String reason = intent.getStringExtra(EXTRA_REASON);
                            scheduleAutoExit("broadcast:" + reason);
                        }
                    }
                };
                IntentFilter filter = new IntentFilter();
                filter.addAction(ACTION_LIVE_STARTED);
                filter.addAction(ACTION_LIVE_ENDED);
                registerLocalReceiver(appContext, receiver, filter);
                stateReceiverRegistered = true;
            } catch (Throwable t) {
                XposedBridge.log(TAG + "state receiver registration failed: " + t);
            }
        }
    }

    private static void registerLocalReceiver(
            Context ctx, BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            ctx.registerReceiver(receiver, filter);
        }
    }

    private static void launchLiveFromMain(
            final Activity activity, final Intent srcIntent, final String reason) {
        long now = SystemClock.uptimeMillis();
        if (now - lastAutoLiveAt < AUTO_LIVE_DEBOUNCE_MS) {
            return;
        }
        lastAutoLiveAt = now;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (!defaultLiveEnabled() || isLiveSessionRunning()) {
                    return;
                }
                if (!autoAuthEnabled() && isLocked(activity)) {
                    return;
                }
                try {
                    Intent live = buildLiveIntent(activity, srcIntent);
                    if (autoAuthEnabled() && isLocked(activity)) {
                        spoofUntil = SystemClock.uptimeMillis() + SPOOF_MS;
                    }
                    XposedBridge.log(TAG + "launching Live from MainActivity (" + reason + ")");
                    activity.startActivity(live);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "in-app auto-Live failed: " + t);
                }
            }
        }, 150L);
    }

    private static void maybeAutoLive(final Activity activity, final Intent floatyIntent) {
        try {
            if (!defaultLiveEnabled()) {
                return;
            }
            int trigger = floatyIntent == null ? -1
                    : floatyIntent.getIntExtra("triggerType", -1);
            if (trigger != 3 || isLiveSessionRunning()) {
                return;
            }
            if (!autoAuthEnabled() && isLocked(activity)) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (now - lastAutoLiveAt < AUTO_LIVE_DEBOUNCE_MS) {
                return;
            }
            lastAutoLiveAt = now;
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    if (!autoAuthEnabled() && isLocked(activity)) {
                        return;
                    }
                    try {
                        Intent live = buildLiveIntent(activity, floatyIntent);
                        if (autoAuthEnabled()) {
                            spoofUntil = SystemClock.uptimeMillis() + SPOOF_MS;
                        }
                        activity.startActivity(live);
                        activity.finish();
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "auto-Live failed: " + t);
                    }
                }
            }, 250L);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "auto-Live setup failed: " + t);
        }
    }

    private static void cacheIntentMetadata(Intent intent) {
        if (intent == null) {
            return;
        }
        try {
            String locale = intent.getStringExtra("primary_locale");
            if (locale != null && !locale.isEmpty()) {
                lastLocale = locale;
            }
            if (intent.hasExtra("account_id")) {
                int account = intent.getIntExtra("account_id", -1);
                if (account >= 0) {
                    lastAccountId = account;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Intent buildLiveIntent(Activity activity, Intent src) {
        Intent intent = new Intent();
        intent.setClassName(TARGET_PKG, MAIN_ACTIVITY);

        String locale = src == null ? null : src.getStringExtra("primary_locale");
        if (locale == null || locale.isEmpty()) {
            locale = lastLocale;
        }
        if (locale == null || locale.isEmpty()) {
            String tag = Locale.getDefault().toLanguageTag();
            locale = (tag != null && !tag.isEmpty()) ? tag : "en-US";
        }

        int account = -1;
        if (src != null && src.hasExtra("account_id")) {
            account = src.getIntExtra("account_id", -1);
        }
        if (account < 0) {
            account = lastAccountId >= 0 ? lastAccountId : 2;
        }

        ClassLoader loader = gsaLoader != null ? gsaLoader : activity.getClassLoader();
        Class<?> conversationMode = XposedHelpers.findClass(
                ROUTER_ARGS_CONVERSATION_MODE, loader);
        Object routerArgs = XposedHelpers.newInstance(conversationMode);

        intent.putExtra("primary_locale", locale);
        intent.putExtra("lumi_t", true);
        intent.putExtra("account_id", account);
        intent.putExtra("robin_router_args", (Parcelable) routerArgs);
        intent.putExtra("ROBIN_DEEPLINK_CONVERSATION", false);
        intent.putExtra("showFullScreen", true);
        intent.putExtra("tracing_intent_id", System.nanoTime());
        intent.putExtra("$tiktok$account_id_owned", true);
        intent.addFlags(0x14008000);
        return intent;
    }

    private static void maybeShowOverKeyguard(Activity activity, Intent intent) {
        try {
            if (!autoAuthEnabled() || !isConversationModeIntent(intent)) {
                return;
            }
            // Keep treating the device as unlocked while Live is on screen.
            spoofUntil = SystemClock.uptimeMillis() + SPOOF_MS;
            setShowWhenLocked(activity);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "showWhenLocked failed: " + t);
        }
    }

    private static boolean isLocked(Activity activity) {
        try {
            KeyguardManager manager = activity.getSystemService(KeyguardManager.class);
            return manager != null
                    && (manager.isKeyguardLocked() || manager.isDeviceLocked());
        } catch (Throwable t) {
            return false;
        }
    }

    private static void setShowWhenLocked(Activity activity) {
        if (Build.VERSION.SDK_INT >= 27) {
            activity.setShowWhenLocked(true);
            activity.setTurnScreenOn(true);
        }
        activity.getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
    }

    private static void clearShowWhenLocked(Activity activity) {
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                activity.setShowWhenLocked(false);
                activity.setTurnScreenOn(false);
            }
            activity.getWindow().clearFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        } catch (Throwable ignored) {
        }
    }

    private static void hookKeyguard(ClassLoader cl) {
        try {
            Class<?> keyguard = XposedHelpers.findClass("android.app.KeyguardManager", cl);

            for (final String method : new String[]{"isKeyguardLocked", "isDeviceLocked"}) {
                XposedBridge.hookAllMethods(keyguard, method, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (Boolean.TRUE.equals(param.getResult())
                                    && SystemClock.uptimeMillis() < spoofUntil
                                    && autoAuthEnabled()) {
                                param.setResult(false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "keyguard spoof failed: " + t);
                        }
                    }
                });
            }

            XposedBridge.hookAllMethods(keyguard, "requestDismissKeyguard", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!autoAuthEnabled()) {
                            return;
                        }
                        if (param.args.length < 2 || !(param.args[0] instanceof Activity)) {
                            return;
                        }
                        Activity activity = (Activity) param.args[0];
                        if (!activity.getClass().getName().contains(AUTH_ACTIVITY)) {
                            return;
                        }
                        final Object callback = param.args[1];
                        if (callback == null) {
                            return;
                        }
                        spoofUntil = SystemClock.uptimeMillis() + SPOOF_MS;
                        new Handler(Looper.getMainLooper()).post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    XposedHelpers.callMethod(callback, "onDismissSucceeded");
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "keyguard callback failed: " + t);
                                }
                            }
                        });
                        param.setResult(null);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "keyguard handling failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "keyguard hooks failed: " + t);
        }
    }

    /**
     * Hooks android.app.Service lifecycle and foreground-stop methods to reliably
     * detect LiveService start and stop even if LiveService stays bound (so onDestroy
     * is delayed) or runs in a separate GSA process from MainActivity.
     */
    private static void hookLiveService(ClassLoader cl) {
        try {
            Class<?> serviceClass = XposedHelpers.findClass("android.app.Service", cl);

            XposedBridge.hookAllMethods(serviceClass, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (isLiveService(param.thisObject)) {
                        markLiveSessionStarted((Service) param.thisObject);
                    }
                }
            });

            XposedBridge.hookAllMethods(serviceClass, "onStartCommand", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (isLiveService(param.thisObject) && !liveServiceRunning) {
                        markLiveSessionStarted((Service) param.thisObject);
                    }
                }
            });

            XposedBridge.hookAllMethods(serviceClass, "stopForeground", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!isLiveService(param.thisObject)) {
                        return;
                    }
                    boolean removesNotification = false;
                    if (param.args.length > 0) {
                        Object arg = param.args[0];
                        if (arg instanceof Boolean) {
                            removesNotification = (Boolean) arg;
                        } else if (arg instanceof Integer) {
                            removesNotification = ((Integer) arg) == Service.STOP_FOREGROUND_REMOVE;
                        }
                    }
                    if (removesNotification) {
                        markLiveSessionEnded((Service) param.thisObject, "stopForeground");
                    }
                }
            });

            XC_MethodHook stopSelfHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (isLiveService(param.thisObject)) {
                        markLiveSessionEnded((Service) param.thisObject, "stopSelf");
                    }
                }
            };
            XposedBridge.hookAllMethods(serviceClass, "stopSelf", stopSelfHook);
            XposedBridge.hookAllMethods(serviceClass, "stopSelfResult", stopSelfHook);

            XposedBridge.hookAllMethods(serviceClass, "onDestroy", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (isLiveService(param.thisObject)) {
                        markLiveSessionEnded((Service) param.thisObject, "onDestroy");
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "LiveService hook failed: " + t);
        }
    }

    private static boolean isLiveService(Object obj) {
        if (obj == null) {
            return false;
        }
        String name = obj.getClass().getName();
        return name.contains(LIVE_SERVICE)
                || (name.contains(".robin.")
                        && (name.contains("LiveService")
                                || name.contains("ConversationModeService")));
    }

    /**
     * Newer GSA versions (e.g. 17.84+) run Gemini Live in-process via
     * ConversationModeControllerImplV3 without starting LiveService, and
     * obfuscate the controller class names. Hook android.util.Log.i to detect
     * the unobfuscated ConversationMode start/stop log markers reliably across
     * GSA updates.
     */
    private static void hookConversationModeLogs(ClassLoader cl) {
        try {
            Class<?> logClass = XposedHelpers.findClass("android.util.Log", cl);
            XposedBridge.hookAllMethods(logClass, "i", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length < 2 || !(param.args[1] instanceof String)) {
                        return;
                    }
                    String msg = (String) param.args[1];
                    if (msg.indexOf("#CM#") < 0 && msg.indexOf("ConversationMode") < 0) {
                        return;
                    }
                    if ((msg.contains("#CM#") && msg.contains("session started"))
                            || (msg.contains("Suppress hotword for ConversationMode")
                                    && msg.contains(". Start"))) {
                        markLiveSessionStarted(AndroidAppHelper.currentApplication());
                    } else if ((msg.contains("#CM#")
                                    && (msg.contains("Controller stopped with reason")
                                            || msg.contains("Logging session stop")))
                            || (msg.contains("Suppress hotword for ConversationMode")
                                    && msg.contains(". End"))) {
                        markLiveSessionEnded(
                                AndroidAppHelper.currentApplication(), "cm-log-stop");
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ConversationMode log hook failed: " + t);
        }
    }

    private static void markLiveSessionStarted(Context ctx) {
        liveServiceRunning = true;
        liveStartedAt = SystemClock.uptimeMillis();
        exitScheduled = false;
        if (ctx != null) {
            try {
                Intent intent = new Intent(ACTION_LIVE_STARTED);
                intent.setPackage(TARGET_PKG);
                ctx.sendBroadcast(intent);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void markLiveSessionEnded(Context ctx, String reason) {
        long now = SystemClock.uptimeMillis();
        boolean isDestroy = "onDestroy".equals(reason);
        if (liveStartedAt != 0L && now - liveStartedAt < MIN_LIVE_DURATION_MS) {
            if (isDestroy) {
                liveServiceRunning = false;
            }
            return;
        }
        if (!liveServiceRunning && liveStartedAt == 0L) {
            return;
        }
        liveServiceRunning = false;
        if (ctx != null) {
            try {
                Intent intent = new Intent(ACTION_LIVE_ENDED);
                intent.setPackage(TARGET_PKG);
                intent.putExtra(EXTRA_REASON, reason);
                ctx.sendBroadcast(intent);
            } catch (Throwable ignored) {
            }
        }
        scheduleAutoExit(reason);
    }

    private static boolean isLiveSessionRunning() {
        return liveServiceRunning;
    }

    private static void trackActivity(Activity activity) {
        synchronized (trackedActivities) {
            Iterator<WeakReference<Activity>> it = trackedActivities.iterator();
            boolean present = false;
            while (it.hasNext()) {
                Activity existing = it.next().get();
                if (existing == null || existing.isDestroyed()) {
                    it.remove();
                } else if (existing == activity) {
                    present = true;
                }
            }
            if (!present) {
                trackedActivities.add(new WeakReference<>(activity));
            }
        }
    }

    private static List<Activity> collectTrackedActivities() {
        List<Activity> result = new ArrayList<>();
        synchronized (trackedActivities) {
            Iterator<WeakReference<Activity>> it = trackedActivities.iterator();
            while (it.hasNext()) {
                Activity activity = it.next().get();
                if (activity == null || activity.isDestroyed()) {
                    it.remove();
                } else if (!activity.isFinishing()) {
                    result.add(activity);
                }
            }
        }
        return result;
    }

    private static void scheduleAutoExit(final String reason) {
        try {
            if (!autoExitEnabled()) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (liveStartedAt != 0L && now - liveStartedAt < MIN_LIVE_DURATION_MS) {
                return;
            }
            if (exitScheduled) {
                return;
            }
            final List<Activity> targets = collectTrackedActivities();
            if (targets.isEmpty()) {
                return;
            }
            exitScheduled = true;
            XposedBridge.log(TAG + "scheduling auto-exit (" + reason + ") for "
                    + targets.size() + " activity(s)");
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        spoofUntil = 0L;
                        for (Activity activity : targets) {
                            if (activity != null
                                    && !activity.isFinishing()
                                    && !activity.isDestroyed()) {
                                clearShowWhenLocked(activity);
                                try {
                                    activity.finishAndRemoveTask();
                                } catch (Throwable ignored) {
                                    activity.finish();
                                }
                                try {
                                    activity.finishAffinity();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "auto-exit failed: " + t);
                    }
                }
            }, 350L);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "auto-exit handling failed: " + t);
        }
    }

    private static boolean isConversationModeIntent(Intent intent) {
        if (intent == null) {
            return false;
        }
        try {
            if (gsaLoader != null) {
                intent.setExtrasClassLoader(gsaLoader);
            }
            Bundle extras = intent.getExtras();
            if (extras == null || !extras.containsKey("robin_router_args")) {
                return false;
            }
            Object args = extras.get("robin_router_args");
            if (args == null) {
                return false;
            }
            return args.getClass().getName().contains("ConversationMode");
        } catch (Throwable t) {
            Bundle extras = intent.getExtras();
            return extras != null && extras.containsKey("robin_router_args");
        }
    }

    private static boolean isHotwordMainIntent(Intent intent) {
        if (intent == null || isConversationModeIntent(intent)) {
            return false;
        }
        try {
            if (intent.getIntExtra("triggerType", -1) == 3) {
                return true;
            }
            String action = intent.getAction();
            return "android.intent.action.VOICE_COMMAND".equals(action)
                    || "android.intent.action.ASSIST".equals(action);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void refreshConfig() {
        long now = SystemClock.uptimeMillis();
        if (now - configCheckedAt < CONFIG_REFRESH_MS) {
            return;
        }
        configCheckedAt = now;
        boolean defaultLive = Config.DEFAULT_ENABLED;
        boolean autoAuth = Config.DEFAULT_ENABLED;
        boolean autoExit = Config.DEFAULT_ENABLED;
        try {
            android.app.Application app = AndroidAppHelper.currentApplication();
            if (app != null) {
                Bundle values = app.getContentResolver().call(
                        Config.CONTENT_URI, "get", null, null);
                if (values != null) {
                    defaultLive = values.getBoolean(
                            Config.KEY_DEFAULT_LIVE, Config.DEFAULT_ENABLED);
                    autoAuth = values.getBoolean(
                            Config.KEY_AUTO_AUTH, Config.DEFAULT_ENABLED);
                    autoExit = values.getBoolean(
                            Config.KEY_AUTO_EXIT, Config.DEFAULT_ENABLED);
                }
            }
        } catch (Throwable ignored) {
            // Provider unavailable: keep the defaults (all enabled).
        }
        cfgDefaultLive = defaultLive;
        cfgAutoAuth = autoAuth;
        cfgAutoExit = autoExit;
    }

    private static boolean defaultLiveEnabled() {
        refreshConfig();
        return cfgDefaultLive;
    }

    private static boolean autoAuthEnabled() {
        refreshConfig();
        return cfgAutoAuth;
    }

    private static boolean autoExitEnabled() {
        refreshConfig();
        return cfgAutoExit;
    }
}
