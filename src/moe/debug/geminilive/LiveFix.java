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
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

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
 * - Default Live:
 *   * Outside Gemini: launch Live MainActivity when a hotword wake creates
 *     FloatyActivity.
 *   * Inside Gemini: rewrite the incoming hotword STT Intent in-place to
 *     RobinRouterArgs$FullScreen$ConversationMode bound to the currently
 *     visible chat's ChatControllerId (from LiveUiViewModel), switching the
 *     active conversation directly into Live without opening a new chat,
 *     stealing the mic for STT, or breaking subsequent hotword wakes.
 * - Voice exit app: close the entire Gemini task only when explicit
 *   multilingual "exit Gemini" voice commands ("退出 Gemini", "exit Gemini", etc.) are
 *   spoken during Live; tapping X or saying "end session" / "结束对话" only
 *   ends Live and stays in the Gemini chat UI.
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
    private static final String LIVE_UI_VIEW_MODEL =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.ui"
                    + ".conversationmode.LiveUiViewModel";
    private static final String CHAT_CONTROLLER_ID =
            "com.google.android.apps.search.assistant.surfaces.voice.robin.data.ChatControllerId";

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
    private static final long CLOSE_BUTTON_WINDOW_MS = 3000L;
    private static final long VOICE_EXIT_WINDOW_MS = 3500L;

    private static final Pattern EXIT_APP_PATTERN = Pattern.compile(
            "^(?:"
                    // Chinese (Simplified & Traditional)
                    + "(?:请|請|帮我|幫我|给我|給我|直接|立刻|马上|馬上|现在|現在)?"
                    + "(?:退出|关闭|關閉|关掉|關掉|结束|結束)"
                    + "(?:这个|這個|整个|整個|一下)?"
                    + "\\s*(?:gemini|杰米尼|傑米尼)"
                    + "(?:吧|啊|呀|哦|了)?"
                    // English
                    + "|(?:please\\s+)?(?:exit|close|quit|shut\\s*down|leave|kill)"
                    + "\\s+(?:the\\s+|this\\s+|entire\\s+|whole\\s+)?"
                    + "gemini"
                    // Japanese
                    + "|(?:gemini|ジェミニ)\\s*を?(?:終了|閉じて|閉じる|終わって|終わる)(?:して|してください|してね)?"
                    // Korean
                    + "|(?:제미나이|gemini)\\s*(?:을|를)?\\s*(?:종료|닫아|닫기|꺼|꺼줘|나가|나가기)(?:해|해줘|해주세요|하세요)?"
                    // Spanish
                    + "|(?:por\\s+favor\\s+)?(?:salir\\s+de|cerrar)\\s+gemini"
                    // French
                    + "|(?:s'il\\s+(?:te|vous)\\s+plaît\\s+)?(?:quitter|fermer)\\s+gemini"
                    // German
                    + "|(?:bitte\\s+)?(?:gemini\\s+(?:beenden|schließen|schliessen)"
                    + "|(?:beende|schließe|schliesse)\\s+gemini)"
                    // Portuguese
                    + "|(?:por\\s+favor\\s+)?(?:fechar\\s+|sair\\s+do\\s+)gemini"
                    // Italian
                    + "|(?:per\\s+favore\\s+)?(?:chiudi\\s+|esci\\s+da\\s+)gemini"
                    // Russian
                    + "|(?:пожалуйста\\s+)?(?:закрой|закрыть|выйди\\s+из|выйти\\s+из)\\s+(?:gemini|джемини|джеминай)"
                    + ")$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static volatile long spoofUntil = 0L;
    private static volatile long liveStartedAt = 0L;
    private static volatile long liveEndedAt = 0L;
    private static volatile long lastCloseButtonAt = 0L;
    private static volatile long lastExitCommandAt = 0L;
    private static volatile long lastAutoLiveAt = 0L;
    private static volatile long lastInPlaceRewriteAt = 0L;
    private static volatile long lastHotwordBroadcastAt = 0L;
    private static volatile boolean liveServiceRunning = false;
    private static volatile boolean exitScheduled = false;
    private static volatile ClassLoader gsaLoader;
    private static volatile WeakReference<Object> liveController = new WeakReference<>(null);
    private static volatile long controllerStoppedAt = 0L;

    private static volatile String lastLocale = null;
    private static volatile int lastAccountId = -1;
    private static volatile String activeChatUuid = null;

    private static final List<WeakReference<Activity>> trackedActivities = new ArrayList<>();
    private static final WeakHashMap<Activity, BroadcastReceiver> hotwordReceivers =
            new WeakHashMap<>();
    private static volatile boolean stateReceiverRegistered = false;

    private static volatile long configCheckedAt = 0L;
    private static volatile boolean cfgDefaultLive = true;
    private static volatile boolean cfgAutoAuth = true;
    private static volatile boolean cfgAutoExit = true;
    private static volatile String cfgChineseMode = "off";
    private static volatile boolean geminiVisible = false;
    private static final WeakHashMap<android.widget.TextView, CharSequence> originalHints = new WeakHashMap<>();
    private static final ThreadLocal<Boolean> updatingHint = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> convertingText = new ThreadLocal<>();
    private static final android.icu.text.Transliterator TO_TRADITIONAL =
            android.icu.text.Transliterator.getInstance("Hans-Hant");
    private static final android.icu.text.Transliterator TO_SIMPLIFIED =
            android.icu.text.Transliterator.getInstance("Hant-Hans");

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if ("moe.debug.geminilive".equals(lp.packageName)) {
            try {
                XposedHelpers.findAndHookMethod("moe.debug.geminilive.SettingsActivity",
                        lp.classLoader, "isModuleLoaded", new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam param) {
                                param.setResult(true);
                            }
                        });
            } catch (Throwable t) {
                XposedBridge.log(TAG + "settings activation check unavailable: " + t);
            }
            return;
        }
        if (!TARGET_PKG.equals(lp.packageName)) {
            return;
        }
        gsaLoader = lp.classLoader;
        hookActivities(lp.classLoader);
        hookLiveUiViewModel(lp.classLoader);
        hookKeyguard(lp.classLoader);
        hookLiveService(lp.classLoader);
        hookConversationModeLogs(lp.classLoader);
        hookConflictingVoiceInput(lp.classLoader);
        hookLiveMediaFocusLoss(lp.classLoader);
        hookLiveController(lp.classLoader);
        hookSuppressionTimeout(lp.classLoader);
        hookTranscriptText(lp.classLoader);
        hookChineseDisplay(lp.classLoader);
        hookVoiceInteraction(lp.classLoader);
        XposedBridge.log(TAG + "active in " + lp.processName);
    }

    // Google App 17.84.16: let Live continue when another audio client takes
    // focus or asks it to duck. Other causes, especially calls, stay unchanged.
    private static void hookLiveMediaFocusLoss(ClassLoader cl) {
        try {
            Class<?> observer = XposedHelpers.findClassIfExists("bpof", cl);
            Class<?> focusException = XposedHelpers.findClassIfExists("bpoc", cl);
            Class<?> unit = XposedHelpers.findClassIfExists("ihjt", cl);
            if (observer == null || focusException == null || unit == null) return;
            final Object result = XposedHelpers.getStaticObjectField(unit, "a");
            XposedBridge.hookAllMethods(observer, "invokeSuspend", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Throwable failure = param.getThrowable();
                    if (failure == null || !focusException.isInstance(failure)) return;
                    try {
                        Object reason = XposedHelpers.getObjectField(failure, "a");
                        if (!(reason instanceof Enum<?>)) return;
                        String name = ((Enum<?>) reason).name();
                        if ("REASON_LOST_TO_OTHER_CLIENT".equals(name)
                                || "REASON_LOST_TRANSIENT_CAN_DUCK".equals(name)) {
                            XposedBridge.log(TAG + "keeping Live active after audio focus loss: " + name);
                            param.setResult(result);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "audio focus handling unavailable: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "audio focus hook unavailable: " + t);
        }
    }

    // Google App 17.84.16 may open regular voice input after an in-place Live
    // rewrite, stealing focus from the just-started Live session. Let the
    // surrounding coroutine finish normally while skipping that one mic open.
    private static void hookConflictingVoiceInput(ClassLoader cl) {
        try {
            Class<?> openMic = XposedHelpers.findClassIfExists("aoxt", cl);
            Class<?> voice = XposedHelpers.findClassIfExists(
                    "com.google.android.apps.search.assistant.surfaces.voice.robin.AutoModality$Voice", cl);
            Class<?> unit = XposedHelpers.findClassIfExists("ihjt", cl);
            if (openMic == null || voice == null || unit == null) return;
            final Object result = XposedHelpers.getStaticObjectField(unit, "a");
            for (Method method : openMic.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if (!method.getName().equals("b") || p.length != 2 || p[0] != voice) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        long elapsed = SystemClock.uptimeMillis() - lastInPlaceRewriteAt;
                        if (lastInPlaceRewriteAt != 0L && elapsed >= 0L && elapsed < 1500L
                                && defaultLiveEnabled() && isLiveSessionRunning()) {
                            XposedBridge.log(TAG + "skipped competing voice input during Live launch");
                            param.setResult(result);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "voice input conflict hook unavailable: " + t);
        }
    }

    private static String convertChinese(String value) {
        if (value == null || Boolean.TRUE.equals(convertingText.get())) return value;
        try {
            convertingText.set(true);
            refreshConfig();
            android.icu.text.Transliterator transform = "traditional".equals(cfgChineseMode)
                    ? TO_TRADITIONAL : "simplified".equals(cfgChineseMode) ? TO_SIMPLIFIED : null;
            if (transform == null) return value;
            synchronized (transform) {
                return transform.transliterate(value);
            }
        } catch (Throwable ignored) {
            return value;
        } finally {
            convertingText.remove();
        }
    }

    private static void hookChineseDisplay(ClassLoader cl) {
        try {
            Class<?> textView = XposedHelpers.findClassIfExists("android.widget.TextView", cl);
            if (textView != null) XposedBridge.hookAllMethods(textView, "setHint", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(updatingHint.get()) || param.args.length == 0
                            || !(param.args[0] instanceof CharSequence)
                            || !isChatHintView((View) param.thisObject)) return;
                    CharSequence original = (CharSequence) param.args[0];
                    synchronized (originalHints) {
                        originalHints.put((android.widget.TextView) param.thisObject, original);
                    }
                    param.args[0] = convertHint(original);
                }
            });
            if (textView != null) XposedBridge.hookAllMethods(textView, "setText", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (!geminiVisible || param.thisObject instanceof android.widget.EditText
                            || param.args.length == 0 || !(param.args[0] instanceof CharSequence)) return;
                    CharSequence original = (CharSequence) param.args[0];
                    String converted = convertChinese(original.toString());
                    if (original instanceof android.text.Spanned) {
                        if (converted.length() != original.length()) return;
                        android.text.SpannableString styled = new android.text.SpannableString(converted);
                        android.text.TextUtils.copySpansFrom((android.text.Spanned) original, 0,
                                original.length(), Object.class, styled, 0);
                        param.args[0] = styled;
                    } else {
                        param.args[0] = converted;
                    }
                }
            });
            Class<?> annotated = XposedHelpers.findClassIfExists("androidx.compose.ui.text.AnnotatedString", cl);
            if (annotated != null) XposedBridge.hookAllConstructors(annotated, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (!geminiVisible || param.args.length == 0 || !(param.args[0] instanceof String)) return;
                    for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                        String name = frame.getClassName();
                        if (name.contains("TextField") || name.contains("text.input")) return;
                    }
                    String original = (String) param.args[0];
                    String converted = convertChinese(original);
                    // Compose ranges use character offsets; never invalidate them.
                    if (converted.length() == original.length()) param.args[0] = converted;
                }
            });
            // Google App 17.84.16 obfuscates Compose AnnotatedString to kbi.
            // Convert the value passed to the display node, preserving its ranges;
            // do not mutate the source object used by editing or application logic.
            final Class<?> annotatedObfuscated = XposedHelpers.findClassIfExists("kbi", cl);
            Class<?> textNode = XposedHelpers.findClassIfExists("fzj", cl);
            if (annotatedObfuscated != null && textNode != null) {
                XC_MethodHook displayHook = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (!geminiVisible || param.args.length == 0
                                || !annotatedObfuscated.isInstance(param.args[0])) return;
                        try {
                            Object original = param.args[0];
                            String text = (String) XposedHelpers.getObjectField(original, "b");
                            String converted = convertChinese(text);
                            if (text == null || converted == null || text.equals(converted)
                                    || text.length() != converted.length()) return;
                            Object ranges = XposedHelpers.getObjectField(original, "a");
                            param.args[0] = XposedHelpers.newInstance(
                                    annotatedObfuscated, ranges, converted);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "Chinese Compose conversion failed: " + t);
                        }
                    }
                };
                XposedBridge.hookAllConstructors(textNode, displayHook);
                for (Method method : textNode.getDeclaredMethods()) {
                    Class<?>[] params = method.getParameterTypes();
                    if (method.getName().equals("w") && params.length == 1
                            && params[0] == annotatedObfuscated) {
                        XposedBridge.hookMethod(method, displayHook);
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Chinese display hook unavailable: " + t);
        }
    }

    private static boolean isChatHintView(View view) {
        try {
            String id = view.getResources().getResourceEntryName(view.getId());
            return id.startsWith("assistant_robin_input_collapsed_text")
                    || id.startsWith("assistant_robin_input_expanded_text");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static CharSequence convertHint(CharSequence original) {
        if (original == null) return null;
        String result = convertChinese(original.toString());
        if (original instanceof android.text.Spanned) {
            if (result.length() != original.length()) return original;
            android.text.SpannableString styled = new android.text.SpannableString(result);
            android.text.TextUtils.copySpansFrom((android.text.Spanned) original, 0,
                    original.length(), Object.class, styled, 0);
            return styled;
        }
        return result;
    }

    private static void refreshChatHints(View view) {
        if (view == null) return;
        if (view instanceof android.widget.TextView && isChatHintView(view)) {
            android.widget.TextView input = (android.widget.TextView) view;
            CharSequence original;
            synchronized (originalHints) {
                original = originalHints.get(input);
                if (original == null) {
                    original = input.getHint();
                    if (original != null) originalHints.put(input, original);
                }
            }
            if (original != null) {
                try {
                    updatingHint.set(true);
                    input.setHint(convertHint(original));
                } finally {
                    updatingHint.remove();
                }
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) refreshChatHints(group.getChildAt(i));
        }
    }

    // Capture the controller that starts Live, so an explicit exit command can
    // use Google's own stop path before removing the Gemini activity.
    private static void hookLiveController(ClassLoader cl) {
        try {
            Class<?> controller = XposedHelpers.findClassIfExists("bplu", cl);
            if (controller == null) return;
            for (Method method : controller.getDeclaredMethods()) {
                if (!method.getName().equals("E") || method.getParameterTypes().length != 14) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        liveController = new WeakReference<>(param.thisObject);
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Live controller hook unavailable: " + t);
        }
    }

    // Google App 17.84.16 suppression service. Cap non-Live timeouts to 1 s.
    private static void hookSuppressionTimeout(ClassLoader cl) {
        try {
            final Class<?> service = XposedHelpers.findClassIfExists("fnkb", cl);
            final Class<?> request = XposedHelpers.findClassIfExists("fnju", cl);
            final Class<?> converter = XposedHelpers.findClassIfExists("hszf", cl);
            final Class<?> duration = XposedHelpers.findClassIfExists("j$.time.Duration", cl);
            if (service == null || request == null || converter == null || duration == null) return;
            for (Method method : service.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if (!method.getName().equals("b") || p.length != 1 || p[0] != request) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object original = param.args[0];
                            // Proto reason 2 means ROBIN_CONVERSATION_MODE_ACTIVE.
                            if (original == null || XposedHelpers.getIntField(original, "d") == 2) return;
                            int flags = XposedHelpers.getIntField(original, "b");
                            Object limit = (flags & 8) != 0
                                    ? XposedHelpers.getObjectField(original, "f")
                                    : XposedHelpers.getObjectField(param.thisObject, "f");
                            if (limit == null) return;
                            Object oldDuration = XposedHelpers.callStaticMethod(converter, "c", limit);
                            long millis = ((Number) XposedHelpers.callMethod(oldDuration, "toMillis")).longValue();
                            if (millis <= 1000L) return;
                            Object shortDuration = XposedHelpers.callStaticMethod(duration, "ofMillis", 1000L);
                            Object shortProto = XposedHelpers.callStaticMethod(converter, "a", shortDuration);
                            Object builder = XposedHelpers.callMethod(original, "toBuilder");
                            XposedHelpers.callMethod(builder, "copyOnWrite");
                            Object mutable = XposedHelpers.getObjectField(builder, "instance");
                            XposedHelpers.setObjectField(mutable, "f", shortProto);
                            XposedHelpers.setIntField(mutable, "b", XposedHelpers.getIntField(mutable, "b") | 8);
                            param.args[0] = XposedHelpers.callMethod(builder, "build");
                            XposedBridge.log(TAG + "suppression timeout capped " + millis + "ms -> 1000ms");
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "suppression timeout change failed: " + t);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "suppression timeout hook unavailable: " + t);
        }
    }


    /**
     * Tracks the ChatControllerId UUID of the currently active chat page via the
     * unobfuscated LiveUiViewModel and ChatControllerId classes.
     */
    private static void hookLiveUiViewModel(ClassLoader cl) {
        try {
            final Class<?> vmClass = XposedHelpers.findClassIfExists(LIVE_UI_VIEW_MODEL, cl);
            final Class<?> chatIdClass = XposedHelpers.findClassIfExists(CHAT_CONTROLLER_ID, cl);
            if (vmClass == null || chatIdClass == null) {
                return;
            }

            Method getter = null;
            for (Method m : vmClass.getDeclaredMethods()) {
                if (m.getParameterTypes().length == 0
                        && chatIdClass.equals(m.getReturnType())) {
                    m.setAccessible(true);
                    getter = m;
                    break;
                }
            }
            final Method chatIdGetter = getter;

            Field uuidFld = null;
            for (Field f : chatIdClass.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && UUID.class.equals(f.getType())) {
                    f.setAccessible(true);
                    uuidFld = f;
                    break;
                }
            }
            final Field uuidField = uuidFld;

            for (Method m : vmClass.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || !Void.TYPE.equals(m.getReturnType())) {
                    continue;
                }
                Class<?>[] params = m.getParameterTypes();
                // Hook 2-arg (ChatControllerId, Lbope) method and 1-arg lifecycle check G(Lxwj;)
                if (params.length == 2 && chatIdClass.equals(params[0])) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            recordChatControllerId(param.args[0], uuidField);
                        }
                    });
                } else if (params.length == 1
                        && !params[0].isPrimitive()
                        && !params[0].getName().startsWith("java.")) {
                    final String paramTypeName = params[0].getName();
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Looper.myLooper() != Looper.getMainLooper()
                                    || chatIdGetter == null) {
                                return;
                            }
                            // Skip startSession(Lbope) overload; only capture from lifecycle check
                            if (param.args[0] != null
                                    && param.args[0].getClass().getSuperclass() != null
                                    && paramTypeName.length() <= 6) {
                                try {
                                    Object chatId = chatIdGetter.invoke(param.thisObject);
                                    recordChatControllerId(chatId, uuidField);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    });
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "LiveUiViewModel hook failed: " + t);
        }
    }

    private static void recordChatControllerId(Object chatIdObj, Field uuidField) {
        if (chatIdObj == null) {
            return;
        }
        try {
            String uuidStr = null;
            if (uuidField != null) {
                Object u = uuidField.get(chatIdObj);
                if (u != null) {
                    uuidStr = u.toString();
                }
            }
            if (uuidStr != null && !uuidStr.isEmpty()) {
                activeChatUuid = uuidStr;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void hookActivities(ClassLoader cl) {
        try {
            Class<?> activityClass = XposedHelpers.findClass("android.app.Activity", cl);

            // Rewrite incoming in-app hotword Intents BEFORE MainActivity.onNewIntent runs!
            // Letting onNewIntent execute normally with the rewritten ConversationMode args
            // preserves all hotword lifecycle tokens (so future hotwords never get suppressed),
            // avoids ZeroState ("Showing the cached Home" + STT mic conflict), and binds
            // directly to the currently open chat's ChatControllerId.
            Class<?> instrClass = XposedHelpers.findClassIfExists(
                    "android.app.Instrumentation", cl);
            if (instrClass != null) {
                XposedBridge.hookAllMethods(
                        instrClass, "callActivityOnNewIntent", new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (param.args.length < 2
                                            || !(param.args[0] instanceof Activity)
                                            || !(param.args[1] instanceof Intent)) {
                                        return;
                                    }
                                    Activity activity = (Activity) param.args[0];
                                    if (!activity.getClass().getName().contains(MAIN_ACTIVITY)) {
                                        return;
                                    }
                                    Intent intent = (Intent) param.args[1];
                                    cacheIntentMetadata(intent);
                                    if (!defaultLiveEnabled()
                                            || isLiveSessionRunning()
                                            || !isHotwordMainIntent(intent)) {
                                        return;
                                    }
                                    if (!autoAuthEnabled() && isLocked(activity)) {
                                        return;
                                    }
                                    String chatUuid = isExistingChatVisible(activity)
                                            ? activeChatUuid : null;
                                    if (rewriteIntentToConversationMode(
                                            activity, intent, chatUuid)) {
                                        long now = SystemClock.uptimeMillis();
                                        lastInPlaceRewriteAt = now;
                                        lastAutoLiveAt = now;
                                        exitScheduled = false;
                                        XposedBridge.log(TAG
                                                + "rewrote in-app hotword onNewIntent to Live (chat="
                                                + (chatUuid != null ? chatUuid : "new") + ")");
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG
                                            + "callActivityOnNewIntent rewrite failed: " + t);
                                }
                            }
                        });
            }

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
                        geminiVisible = true;
                        final View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
                        if (decor != null) {
                            decor.post(() -> refreshChatHints(decor));
                            decor.postDelayed(() -> refreshChatHints(decor), 500L);
                        }
                        trackActivity(activity);
                        ensureStateReceiverRegistered(activity.getApplicationContext());
                        try {
                            activity.getContentResolver().call(Config.CONTENT_URI, "heartbeat", null, null);
                        } catch (Throwable ignored) { }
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
                            geminiVisible = false;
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
     * Mutates an incoming hotword Intent in-place so its robin_router_args becomes
     * RobinRouterArgs$FullScreen$ConversationMode(Lbope) while keeping all original
     * hotword/invocation extras intact. When chatUuid is non-null, sets Lbope.c = chatUuid
     * (and bitmask Lbope.b |= 1) so GSA starts Live inside that exact existing chat.
     */
    private static boolean rewriteIntentToConversationMode(
            Activity activity, Intent intent, String chatUuid) {
        try {
            ClassLoader loader = gsaLoader != null ? gsaLoader : activity.getClassLoader();
            Parcelable routerArgs = buildConversationModeArgs(loader, chatUuid);
            if (routerArgs == null) {
                return false;
            }
            intent.putExtra("robin_router_args", routerArgs);
            intent.putExtra("lumi_t", true);
            intent.putExtra("ROBIN_DEEPLINK_CONVERSATION", false);
            intent.putExtra("showFullScreen", true);
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "rewriteIntentToConversationMode failed: " + t);
            return false;
        }
    }

    private static Parcelable buildConversationModeArgs(ClassLoader loader, String chatUuid) {
        try {
            Class<?> cmClass = XposedHelpers.findClass(ROUTER_ARGS_CONVERSATION_MODE, loader);
            Object defaultCm = XposedHelpers.newInstance(cmClass);
            if (chatUuid == null || chatUuid.isEmpty()) {
                return (Parcelable) defaultCm;
            }

            // Find the single non-static proto field (Lbope) on ConversationMode.
            Field protoField = null;
            for (Field f : cmClass.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    protoField = f;
                    break;
                }
            }
            if (protoField == null) {
                return (Parcelable) defaultCm;
            }
            Object defaultProto = protoField.get(defaultCm);
            if (defaultProto == null) {
                return (Parcelable) defaultCm;
            }

            // GeneratedMessageLite.createBuilder() / copyOnWrite() / instance / build()
            Object builder = XposedHelpers.callMethod(defaultProto, "createBuilder");
            XposedHelpers.callMethod(builder, "copyOnWrite");
            Object instance = XposedHelpers.getObjectField(builder, "instance");

            Field bitmaskField = null;
            Field chatIdStrField = null;
            for (Field f : instance.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                if (bitmaskField == null && Integer.TYPE.equals(f.getType())) {
                    f.setAccessible(true);
                    bitmaskField = f;
                } else if (chatIdStrField == null && String.class.equals(f.getType())) {
                    f.setAccessible(true);
                    chatIdStrField = f;
                }
                if (bitmaskField != null && chatIdStrField != null) {
                    break;
                }
            }
            if (bitmaskField == null || chatIdStrField == null) {
                return (Parcelable) defaultCm;
            }

            int bits = bitmaskField.getInt(instance);
            bitmaskField.setInt(instance, bits | 1);
            chatIdStrField.set(instance, chatUuid);

            Object builtProto = XposedHelpers.callMethod(builder, "build");
            Constructor<?> ctor = cmClass.getDeclaredConstructor(protoField.getType());
            ctor.setAccessible(true);
            return (Parcelable) ctor.newInstance(builtProto);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "buildConversationModeArgs with chatUuid failed: " + t);
            try {
                Class<?> cmClass = XposedHelpers.findClass(ROUTER_ARGS_CONVERSATION_MODE, loader);
                return (Parcelable) XposedHelpers.newInstance(cmClass);
            } catch (Throwable inner) {
                return null;
            }
        }
    }

    private static boolean isExistingChatVisible(Activity activity) {
        try {
            View root = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
            if (root == null) {
                return false;
            }
            int containerId = activity.getResources().getIdentifier(
                    "assistant_robin_chat_history_container", "id", TARGET_PKG);
            if (containerId != 0 && findVisibleViewById(root, containerId) != null) {
                return true;
            }
            int listId = activity.getResources().getIdentifier(
                    "assistant_robin_chat_history_list", "id", TARGET_PKG);
            return listId != 0 && findVisibleViewById(root, listId) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Fallback hook on VoiceInteractionService / VoiceInteractionSession in case a
     * device/GSA build triggers in-app hotword without delivering MainActivity.onNewIntent.
     * Waits 600ms so callActivityOnNewIntent always takes precedence when present.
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
                    final String reason = intent.getStringExtra(EXTRA_REASON);
                    // Wait 600ms: in normal GSA flow, callActivityOnNewIntent intercepts
                    // and rewrites the Intent within ~50ms, setting lastInPlaceRewriteAt.
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            long now = SystemClock.uptimeMillis();
                            if (now - lastInPlaceRewriteAt < 2000L
                                    || now - lastAutoLiveAt < AUTO_LIVE_DEBOUNCE_MS) {
                                return;
                            }
                            if (activity.isFinishing() || activity.isDestroyed()
                                    || !defaultLiveEnabled() || isLiveSessionRunning()) {
                                return;
                            }
                            if (!autoAuthEnabled() && isLocked(activity)) {
                                return;
                            }
                            if (tryClickInAppLiveButton(activity)) {
                                lastAutoLiveAt = now;
                                XposedBridge.log(TAG + "fallback clicked in-chat Live button ("
                                        + reason + ")");
                            }
                        }
                    }, 600L);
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
                            liveEndedAt = 0L;
                            lastExitCommandAt = 0L;
                            exitScheduled = false;
                        } else if (ACTION_LIVE_ENDED.equals(action)) {
                            long now = SystemClock.uptimeMillis();
                            liveServiceRunning = false;
                            liveEndedAt = now;
                            if (lastCloseButtonAt != 0L
                                    && (now - lastCloseButtonAt) < CLOSE_BUTTON_WINDOW_MS) {
                                return;
                            }
                            if (lastExitCommandAt != 0L
                                    && lastExitCommandAt >= liveStartedAt
                                    && (now - lastExitCommandAt) < VOICE_EXIT_WINDOW_MS) {
                                String reason = intent.getStringExtra(EXTRA_REASON);
                                scheduleAutoExit("broadcast:" + reason);
                            }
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

    private static boolean tryClickInAppLiveButton(Activity activity) {
        return tryTapViewByIds(activity,
                "assistant_robin_input_voice_chat_button_compose",
                "assistant_robin_input_voice_chat_button");
    }

    private static boolean tryTapViewByIds(Activity activity, String... idNames) {
        try {
            View root = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
            if (root == null) {
                return false;
            }
            for (String idName : idNames) {
                int resId = activity.getResources().getIdentifier(idName, "id", TARGET_PKG);
                if (resId == 0) {
                    continue;
                }
                View view = findVisibleViewById(root, resId);
                if (view == null) {
                    continue;
                }
                long downTime = SystemClock.uptimeMillis();
                float cx = view.getWidth() / 2f;
                float cy = view.getHeight() / 2f;
                MotionEvent down = MotionEvent.obtain(
                        downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0);
                MotionEvent up = MotionEvent.obtain(
                        downTime, downTime + 25L, MotionEvent.ACTION_UP, cx, cy, 0);
                try {
                    view.dispatchTouchEvent(down);
                    view.dispatchTouchEvent(up);
                } finally {
                    down.recycle();
                    up.recycle();
                }
                return true;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "synthetic tap failed: " + t);
        }
        return false;
    }

    private static View findVisibleViewById(View node, int resId) {
        if (node == null || node.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (node.getId() == resId
                && node.isShown()
                && node.getWidth() > 0
                && node.getHeight() > 0) {
            return node;
        }
        if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findVisibleViewById(group.getChildAt(i), resId);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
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
                        Intent live = buildLiveIntent(activity, floatyIntent, null);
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

    private static Intent buildLiveIntent(Activity activity, Intent src, String chatUuid) {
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
        Parcelable routerArgs = buildConversationModeArgs(loader, chatUuid);

        intent.putExtra("primary_locale", locale);
        intent.putExtra("lumi_t", true);
        intent.putExtra("account_id", account);
        intent.putExtra("robin_router_args", routerArgs);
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
                    if (msg.contains("#CM#") && msg.contains("Controller stopped with reason")) {
                        controllerStoppedAt = SystemClock.uptimeMillis();
                    }
                    if (msg.indexOf("onCloseButtonClick") >= 0) {
                        lastCloseButtonAt = SystemClock.uptimeMillis();
                        return;
                    }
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
                                AndroidAppHelper.currentApplication(),
                                msg.contains("#CM#") && msg.contains("Controller stopped with reason")
                                        ? "cm-controller-stopped" : "cm-log-stop");
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ConversationMode log hook failed: " + t);
        }
    }

    private static void hookTranscriptText(ClassLoader cl) {
        try {
            Class<?> textViewClass = XposedHelpers.findClassIfExists(
                    "android.widget.TextView", cl);
            if (textViewClass != null) {
                XposedBridge.hookAllMethods(textViewClass, "setText", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args.length > 0 && param.args[0] instanceof CharSequence) {
                            inspectPossibleExitCommand((CharSequence) param.args[0], "TextView");
                        }
                    }
                });
            }

            Class<?> annotatedStringClass = XposedHelpers.findClassIfExists(
                    "androidx.compose.ui.text.AnnotatedString", cl);
            if (annotatedStringClass != null) {
                XposedBridge.hookAllConstructors(annotatedStringClass, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args.length > 0 && param.args[0] instanceof String) {
                            inspectPossibleExitCommand((String) param.args[0], "Compose");
                        }
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "transcript text hook failed: " + t);
        }
    }

    private static void inspectPossibleExitCommand(CharSequence raw, String source) {
        if (raw == null || !autoExitEnabled()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        boolean inLive = liveServiceRunning;
        boolean justEnded = liveEndedAt != 0L && (now - liveEndedAt) < VOICE_EXIT_WINDOW_MS;
        if (!inLive && !justEnded) {
            return;
        }
        if (lastCloseButtonAt != 0L && (now - lastCloseButtonAt) < CLOSE_BUTTON_WINDOW_MS) {
            return;
        }
        int len = raw.length();
        if (len < 2 || len > 48) {
            return;
        }
        String normalized = normalizeCommand(raw.toString());
        if (normalized.isEmpty() || !EXIT_APP_PATTERN.matcher(normalized).matches()) {
            return;
        }
        lastExitCommandAt = now;
        XposedBridge.log(TAG + "exit-app voice command detected via " + source
                + ": \"" + normalized + "\"");
        scheduleAutoExit("voice-exit-app:" + source);
    }

    private static String normalizeCommand(String input) {
        String s = input.trim();
        s = s.replaceAll("^[\\p{Punct}\\s，。！？、；：「」『』（）【】《》…—~]+", "");
        s = s.replaceAll("[\\p{Punct}\\s，。！？、；：「」『』（）【】《》…—~]+$", "");
        s = s.replaceAll("\\s+", " ");
        return s;
    }

    private static void markLiveSessionStarted(Context ctx) {
        liveServiceRunning = true;
        liveStartedAt = SystemClock.uptimeMillis();
        liveEndedAt = 0L;
        lastExitCommandAt = 0L;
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
        if (liveStartedAt != 0L && now - liveStartedAt < MIN_LIVE_DURATION_MS
                && !"cm-controller-stopped".equals(reason)) {
            if (isDestroy) {
                liveServiceRunning = false;
            }
            return;
        }
        if (!liveServiceRunning && liveStartedAt == 0L) {
            return;
        }
        liveServiceRunning = false;
        liveEndedAt = now;
        if (ctx != null) {
            try {
                Intent intent = new Intent(ACTION_LIVE_ENDED);
                intent.setPackage(TARGET_PKG);
                intent.putExtra(EXTRA_REASON, reason);
                ctx.sendBroadcast(intent);
            } catch (Throwable ignored) {
            }
        }
        if (lastCloseButtonAt != 0L && (now - lastCloseButtonAt) < CLOSE_BUTTON_WINDOW_MS) {
            XposedBridge.log(TAG + "Live closed via X button; staying in Gemini");
            return;
        }
        if (lastExitCommandAt != 0L && lastExitCommandAt >= liveStartedAt
                && (now - lastExitCommandAt) < VOICE_EXIT_WINDOW_MS) {
            scheduleAutoExit(reason);
        }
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
                    stopLiveBeforeExit(targets);
                }
            }, 350L);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "auto-exit handling failed: " + t);
        }
    }

    private static void stopLiveBeforeExit(final List<Activity> targets) {
        if (!liveServiceRunning) {
            finishExitTargets(targets);
            return;
        }
        try {
            Object controller = liveController.get();
            Class<?> reasons = XposedHelpers.findClassIfExists("bpka", gsaLoader);
            if (controller == null || reasons == null) {
                exitScheduled = false;
                XposedBridge.log(TAG + "cannot exit: active Live controller unavailable");
                return;
            }
            final long requestedAt = SystemClock.uptimeMillis();
            Object closeReason = XposedHelpers.getStaticObjectField(reasons, "CLOSE_BUTTON");
            XposedHelpers.callMethod(controller, "s", closeReason, true, null, null, true, null);
            final Handler handler = new Handler(Looper.getMainLooper());
            handler.post(new Runnable() {
                @Override public void run() {
                    if (controllerStoppedAt >= requestedAt) {
                        finishExitTargets(targets);
                    } else if (SystemClock.uptimeMillis() - requestedAt < 5000L) {
                        handler.postDelayed(this, 100L);
                    } else {
                        exitScheduled = false;
                        XposedBridge.log(TAG + "cannot exit: Live stop not confirmed");
                    }
                }
            });
        } catch (Throwable t) {
            exitScheduled = false;
            XposedBridge.log(TAG + "cannot stop Live before exit: " + t);
        }
    }

    private static void finishExitTargets(List<Activity> targets) {
        try {
            spoofUntil = 0L;
            for (Activity activity : targets) {
                if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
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
        String chineseMode = "off";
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
                    chineseMode = values.getString(Config.KEY_CHINESE_MODE, "off");
                }
            }
        } catch (Throwable ignored) {
        }
        cfgDefaultLive = defaultLive;
        cfgAutoAuth = autoAuth;
        cfgAutoExit = autoExit;
        cfgChineseMode = chineseMode;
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
