package com.agy.voice;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.TextUtils;
import android.util.Log;
import android.webkit.WebView;

import com.agy.ui.MainActivity;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native Android Voice-to-Text (SpeechRecognizer + RecognizerIntent fallback)
 * and Text-to-Speech (TTS) bridge for the Antigravity WebView UI.
 */
public final class VoiceBridge {

    private static final String TAG = "VoiceBridge";
    private static volatile Handler mainHandler;

    private static SpeechRecognizer speechRecognizer;
    private static String activeSessionId = null;
    private static boolean activeContinuous = false;
    private static String activeLang = null;
    private static boolean isListening = false;
    private static boolean stopRequested = false;
    private static boolean hasReceivedAnySpeech = false;
    private static boolean usingActivityDialog = false;
    private static final StringBuilder accumulatedTranscript = new StringBuilder();
    private static String lastPartialSegment = "";
    private static Runnable pendingRestartRunnable = null;
    private static Runnable pendingStopTimeoutRunnable = null;

    private static TextToSpeech ttsEngine;
    private static boolean ttsReady = false;
    private static int ttsGeneration = 0;
    private static String pendingTtsText = null;
    private static String pendingTtsLang = null;
    private static final AtomicLong ttsUtteranceSeq = new AtomicLong(0L);
    private static volatile String activeTtsUtteranceId = null;

    interface VoiceLeaseCallbacks {
        void onSttEnded(MainActivity activity);
        void onTtsEnded();
    }

    private static volatile VoiceLeaseCallbacks leaseCallbacks = new VoiceLeaseCallbacks() {
        @Override
        public void onSttEnded(MainActivity activity) {
            try {
                if (activity != null) {
                    activity.setVoiceSttActive(false);
                } else {
                    MainActivity.onVoiceSttEnded();
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onTtsEnded() {
            try {
                MainActivity.onVoiceTtsEnded();
            } catch (Throwable ignored) {
            }
        }
    };

    private static void notifySttEnded(MainActivity activity) {
        VoiceLeaseCallbacks cb = leaseCallbacks;
        if (cb != null) {
            try {
                cb.onSttEnded(activity);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void notifyTtsEnded() {
        VoiceLeaseCallbacks cb = leaseCallbacks;
        if (cb != null) {
            try {
                cb.onTtsEnded();
            } catch (Throwable ignored) {
            }
        }
    }

    private VoiceBridge() {
    }

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            synchronized (VoiceBridge.class) {
                h = mainHandler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    mainHandler = h;
                }
            }
        }
        return h;
    }

    public static boolean isRecognitionAvailable(Context context) {
        if (context == null) {
            return false;
        }
        try {
            if (SpeechRecognizer.isRecognitionAvailable(context)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            return intent.resolveActivity(context.getPackageManager()) != null;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void startListening(final MainActivity activity,
                                      final String sessionId,
                                      final boolean continuous,
                                      final String lang) {
        if (activity == null) {
            return;
        }
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                activity.ensureRecordAudioPermission(new Runnable() {
                    @Override
                    public void run() {
                        startListeningInternal(activity, sessionId, continuous, lang);
                    }
                }, new Runnable() {
                    @Override
                    public void run() {
                        notifySttEnded(activity);
                        emitEvent(activity, sessionId, "error", null,
                                "Microphone permission (RECORD_AUDIO) denied. Please enable microphone access in App Settings.");
                    }
                });
            }
        });
    }

    private static void startListeningInternal(final MainActivity activity,
                                               final String sessionId,
                                               final boolean continuous,
                                               final String lang) {
        destroyRecognizerInternal();

        activeSessionId = sessionId;
        activeContinuous = continuous;
        activeLang = lang;
        isListening = true;
        stopRequested = false;
        hasReceivedAnySpeech = false;
        usingActivityDialog = false;
        accumulatedTranscript.setLength(0);
        lastPartialSegment = "";

        boolean serviceAvailable = false;
        try {
            serviceAvailable = SpeechRecognizer.isRecognitionAvailable(activity);
        } catch (Throwable t) {
            Log.w(TAG, "isRecognitionAvailable check failed: " + t.getMessage());
        }

        if (!serviceAvailable) {
            Log.i(TAG, "SpeechRecognizer service not directly available; trying RecognizerIntent activity");
            if (launchRecognizerActivity(activity, sessionId, lang)) {
                return;
            }
            resetSessionState();
            notifySttEnded(activity);
            emitEvent(activity, sessionId, "fallback_webaudio", null,
                    "Native SpeechRecognizer service unavailable");
            return;
        }

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(activity.getApplicationContext());
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    emitEvent(activity, sessionId, "ready", null, null);
                }

                @Override
                public void onBeginningOfSpeech() {
                    hasReceivedAnySpeech = true;
                }

                @Override
                public void onRmsChanged(float rmsdB) {
                }

                @Override
                public void onBufferReceived(byte[] buffer) {
                }

                @Override
                public void onEndOfSpeech() {
                }

                @Override
                public void onError(int error) {
                    if (!TextUtils.equals(activeSessionId, sessionId)) {
                        return;
                    }
                    Log.w(TAG, "SpeechRecognizer onError: " + error + " (stopRequested=" + stopRequested + ")");

                    // Silence / timeout while user still has mic open: seamlessly restart listening
                    if (error == SpeechRecognizer.ERROR_NO_MATCH
                            || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        if (isListening && !stopRequested) {
                            restartSegmentListening(activity, sessionId);
                            return;
                        }
                        finishSessionSuccess(activity, sessionId);
                        return;
                    }

                    // If stop was already requested, finalize whatever transcript we have
                    if (stopRequested || accumulatedTranscript.length() > 0 || !TextUtils.isEmpty(lastPartialSegment)) {
                        finishSessionSuccess(activity, sessionId);
                        return;
                    }

                    // If SpeechRecognizer failed before any speech was captured (e.g. OEM restriction),
                    // try launching the system voice recognition dialog or fallback to WebAudio
                    destroyRecognizerInternal();
                    if (!usingActivityDialog && launchRecognizerActivity(activity, sessionId, activeLang)) {
                        return;
                    }
                    resetSessionState();
                    notifySttEnded(activity);
                    emitEvent(activity, sessionId, "fallback_webaudio", null,
                            mapErrorMessage(error));
                }

                @Override
                public void onResults(Bundle results) {
                    if (!TextUtils.equals(activeSessionId, sessionId)) {
                        return;
                    }
                    String segment = extractBestMatch(results);
                    if (TextUtils.isEmpty(segment)) {
                        segment = lastPartialSegment;
                    }
                    lastPartialSegment = "";

                    if (!TextUtils.isEmpty(segment)) {
                        hasReceivedAnySpeech = true;
                        if (activeContinuous) {
                            emitEvent(activity, sessionId, "final_segment", segment.trim(), null);
                        } else {
                            appendSegment(segment);
                            emitEvent(activity, sessionId, "partial", accumulatedTranscript.toString(), null);
                        }
                    }

                    if (isListening && !stopRequested) {
                        restartSegmentListening(activity, sessionId);
                    } else {
                        finishSessionSuccess(activity, sessionId);
                    }
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    if (!TextUtils.equals(activeSessionId, sessionId)) {
                        return;
                    }
                    String partial = extractBestMatch(partialResults);
                    if (TextUtils.isEmpty(partial)) {
                        return;
                    }
                    hasReceivedAnySpeech = true;
                    lastPartialSegment = partial;
                    String combined = buildCombinedPreview(partial);
                    emitEvent(activity, sessionId, "partial", combined, null);
                }

                @Override
                public void onEvent(int eventType, Bundle params) {
                }
            });

            emitEvent(activity, sessionId, "ready", null, null);
            speechRecognizer.startListening(buildRecognizerIntent(activity, lang));
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start SpeechRecognizer: " + t.getMessage(), t);
            destroyRecognizerInternal();
            if (launchRecognizerActivity(activity, sessionId, lang)) {
                return;
            }
            resetSessionState();
            notifySttEnded(activity);
            emitEvent(activity, sessionId, "fallback_webaudio", null, t.getMessage());
        }
    }

    private static void restartSegmentListening(final MainActivity activity, final String sessionId) {
        clearPendingRestartCallback();
        final Runnable task = new Runnable() {
            @Override
            public void run() {
                if (pendingRestartRunnable == this) {
                    pendingRestartRunnable = null;
                }
                if (!isListening || stopRequested || !TextUtils.equals(activeSessionId, sessionId)) {
                    return;
                }
                try {
                    if (speechRecognizer != null) {
                        speechRecognizer.cancel();
                        speechRecognizer.startListening(buildRecognizerIntent(activity, activeLang));
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to restart segment listening: " + t.getMessage());
                    finishSessionSuccess(activity, sessionId);
                }
            }
        };
        pendingRestartRunnable = task;
        mainHandler().postDelayed(task, 80);
    }

    public static void stopListening(final MainActivity activity, final String sessionId) {
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                if (activeSessionId == null) {
                    notifySttEnded(activity);
                    return;
                }
                final String targetSession = !TextUtils.isEmpty(sessionId) ? sessionId : activeSessionId;
                stopRequested = true;
                isListening = false;
                clearPendingRestartCallback();
                if (usingActivityDialog) {
                    return;
                }
                if (speechRecognizer != null) {
                    try {
                        speechRecognizer.stopListening();
                    } catch (Throwable ignored) {
                    }
                    // Safety timeout in case onResults is not called after stopListening()
                    clearPendingStopTimeoutCallback();
                    final Runnable timeoutTask = new Runnable() {
                        @Override
                        public void run() {
                            if (pendingStopTimeoutRunnable == this) {
                                pendingStopTimeoutRunnable = null;
                            }
                            if (TextUtils.equals(activeSessionId, targetSession)) {
                                finishSessionSuccess(activity, targetSession);
                            }
                        }
                    };
                    pendingStopTimeoutRunnable = timeoutTask;
                    mainHandler().postDelayed(timeoutTask, 600);
                } else {
                    finishSessionSuccess(activity, targetSession);
                }
            }
        });
    }

    public static void cancelListening(final MainActivity activity, final String sessionId) {
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                clearPendingCallbacks();
                resetSessionState();
                destroyRecognizerInternal();
                notifySttEnded(activity);
            }
        });
    }

    public static void onActivityRecognitionResult(MainActivity activity, int resultCode, Intent data) {
        final String sessionId = activeSessionId;
        if (TextUtils.isEmpty(sessionId)) {
            return;
        }
        usingActivityDialog = false;
        isListening = false;
        stopRequested = true;
        if (resultCode == android.app.Activity.RESULT_OK && data != null) {
            ArrayList<String> matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (matches != null && !matches.isEmpty() && !TextUtils.isEmpty(matches.get(0))) {
                appendSegment(matches.get(0));
            }
        }
        finishSessionSuccess(activity, sessionId);
    }

    private static boolean launchRecognizerActivity(MainActivity activity, String sessionId, String lang) {
        try {
            Intent intent = buildRecognizerIntent(activity, lang);
            intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak now...");
            if (intent.resolveActivity(activity.getPackageManager()) != null) {
                usingActivityDialog = true;
                emitEvent(activity, sessionId, "ready", null, null);
                activity.startActivityForResult(intent, MainActivity.REQUEST_VOICE_RECOGNITION);
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "launchRecognizerActivity failed: " + t.getMessage());
        }
        return false;
    }

    private static void finishSessionSuccess(MainActivity activity, String sessionId) {
        if (!TextUtils.equals(activeSessionId, sessionId)) {
            return;
        }
        if (!TextUtils.isEmpty(lastPartialSegment)) {
            if (activeContinuous) {
                emitEvent(activity, sessionId, "final_segment", lastPartialSegment.trim(), null);
            } else {
                appendSegment(lastPartialSegment);
            }
            lastPartialSegment = "";
        }
        String finalText = accumulatedTranscript.toString().trim();
        if (!activeContinuous && !TextUtils.isEmpty(finalText)) {
            emitEvent(activity, sessionId, "final", finalText, null);
        }
        emitEvent(activity, sessionId, "complete", finalText, null);
        clearPendingCallbacks();
        resetSessionState();
        destroyRecognizerInternal();
        notifySttEnded(activity);
    }

    private static void clearPendingRestartCallback() {
        Handler h = mainHandler;
        if (pendingRestartRunnable != null) {
            if (h != null) {
                h.removeCallbacks(pendingRestartRunnable);
            }
            pendingRestartRunnable = null;
        }
    }

    private static void clearPendingStopTimeoutCallback() {
        Handler h = mainHandler;
        if (pendingStopTimeoutRunnable != null) {
            if (h != null) {
                h.removeCallbacks(pendingStopTimeoutRunnable);
            }
            pendingStopTimeoutRunnable = null;
        }
    }

    private static void clearPendingCallbacks() {
        clearPendingRestartCallback();
        clearPendingStopTimeoutCallback();
    }

    private static void resetSessionState() {
        activeSessionId = null;
        activeContinuous = false;
        activeLang = null;
        isListening = false;
        stopRequested = false;
        hasReceivedAnySpeech = false;
        usingActivityDialog = false;
        accumulatedTranscript.setLength(0);
        lastPartialSegment = "";
    }

    static void releaseQuietly(Runnable first, Runnable second) {
        if (first != null) {
            try {
                first.run();
            } catch (Throwable ignored) {
            }
        }
        if (second != null) {
            try {
                second.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void destroyRecognizerInternal() {
        final SpeechRecognizer recognizer = speechRecognizer;
        speechRecognizer = null;
        if (recognizer != null) {
            releaseQuietly(new Runnable() {
                @Override
                public void run() {
                    recognizer.cancel();
                }
            }, new Runnable() {
                @Override
                public void run() {
                    recognizer.destroy();
                }
            });
        }
    }

    private static Intent buildRecognizerIntent(Context context, String lang) {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.getPackageName());
        if (!TextUtils.isEmpty(lang) && !"auto".equalsIgnoreCase(lang)) {
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang);
        }
        return intent;
    }

    private static String extractBestMatch(Bundle bundle) {
        if (bundle == null) {
            return "";
        }
        ArrayList<String> matches = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (matches != null && !matches.isEmpty()) {
            for (String m : matches) {
                if (m != null && !m.trim().isEmpty()) {
                    return m.trim();
                }
            }
        }
        return "";
    }

    static void appendSegment(String segment) {
        if (segment == null || segment.isEmpty()) {
            return;
        }
        String trimmed = segment.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        if (accumulatedTranscript.length() > 0
                && accumulatedTranscript.charAt(accumulatedTranscript.length() - 1) != ' ') {
            accumulatedTranscript.append(' ');
        }
        accumulatedTranscript.append(trimmed);
    }

    static String buildCombinedPreview(String partial) {
        if (accumulatedTranscript.length() == 0) {
            return partial != null ? partial.trim() : "";
        }
        if (partial == null || partial.isEmpty()) {
            return accumulatedTranscript.toString();
        }
        return accumulatedTranscript.toString() + " " + partial.trim();
    }

    private static String mapErrorMessage(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_AUDIO:
                return "Failed to record audio from microphone";
            case SpeechRecognizer.ERROR_CLIENT:
                return "Client speech recognition service unavailable";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "Microphone permission not granted";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "Network error during voice recognition";
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "No speech detected";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "Voice recognition service is busy";
            case SpeechRecognizer.ERROR_SERVER:
                return "Voice recognition server error";
            default:
                return "Voice recognition failed (code " + error + ")";
        }
    }

    private static void emitEvent(final MainActivity activity,
                                  final String sessionId,
                                  final String type,
                                  final String text,
                                  final String error) {
        if (activity == null) {
            return;
        }
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                WebView wv = activity.getWebView();
                if (wv == null) {
                    return;
                }
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("sessionId", sessionId != null ? sessionId : "");
                    ev.put("type", type != null ? type : "");
                    if (text != null) {
                        ev.put("text", text);
                    }
                    if (error != null) {
                        ev.put("error", error);
                    }
                    String js = "window.__onAgVoiceEvent && window.__onAgVoiceEvent(" + ev.toString() + ");";
                    wv.evaluateJavascript(js, null);
                } catch (Throwable t) {
                    Log.w(TAG, "emitEvent failed: " + t.getMessage());
                }
            }
        });
    }

    /** Speaks text aloud using Android's native TextToSpeech engine. */
    public static void speakText(final Context context, final String text, final String lang) {
        if (context == null || TextUtils.isEmpty(text)) {
            notifyTtsEnded();
            return;
        }
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                if (ttsEngine == null) {
                    pendingTtsText = text;
                    pendingTtsLang = lang;
                    final int gen = ++ttsGeneration;
                    final TextToSpeech[] created = new TextToSpeech[1];
                    created[0] = new TextToSpeech(context.getApplicationContext(), new TextToSpeech.OnInitListener() {
                        @Override
                        public void onInit(final int status) {
                            mainHandler().post(new Runnable() {
                                @Override
                                public void run() {
                                    onTtsInitResult(gen, status, created[0]);
                                }
                            });
                        }
                    });
                    installUtteranceProgressListener(created[0]);
                    ttsEngine = created[0];
                } else if (ttsReady) {
                    speakTextInternal(text, lang);
                } else {
                    pendingTtsText = text;
                    pendingTtsLang = lang;
                }
            }
        });
    }

    private static void installUtteranceProgressListener(TextToSpeech engine) {
        if (engine == null) {
            return;
        }
        try {
            engine.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                }

                @Override
                public void onDone(String utteranceId) {
                    onTtsUtteranceFinished(utteranceId);
                }

                @Override
                @SuppressWarnings("deprecation")
                public void onError(String utteranceId) {
                    onTtsUtteranceFinished(utteranceId);
                }

                @Override
                public void onError(String utteranceId, int errorCode) {
                    onTtsUtteranceFinished(utteranceId);
                }

                @Override
                public void onStop(String utteranceId, boolean interrupted) {
                    onTtsUtteranceFinished(utteranceId);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "installUtteranceProgressListener failed: " + t.getMessage());
        }
    }

    static boolean onTtsUtteranceFinished(String utteranceId) {
        String current = activeTtsUtteranceId;
        if (current == null || !current.equals(utteranceId)) {
            return false;
        }
        activeTtsUtteranceId = null;
        notifyTtsEnded();
        return true;
    }

    static boolean onTtsInitResult(int gen, int status, TextToSpeech createdEngine) {
        if (gen != ttsGeneration || (createdEngine != null && createdEngine != ttsEngine)) {
            if (createdEngine != null && createdEngine != ttsEngine) {
                shutdownTtsEngine(createdEngine);
            }
            return false;
        }
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true;
            if (pendingTtsText != null) {
                String t = pendingTtsText;
                String l = pendingTtsLang;
                pendingTtsText = null;
                pendingTtsLang = null;
                speakTextInternal(t, l);
            }
            return true;
        }
        shutdownTtsInternal();
        return false;
    }

    private static void speakTextInternal(String text, String lang) {
        if (ttsEngine == null || !ttsReady) {
            activeTtsUtteranceId = null;
            notifyTtsEnded();
            return;
        }
        String utteranceId = "agy-tts-" + ttsUtteranceSeq.incrementAndGet();
        activeTtsUtteranceId = utteranceId;
        try {
            if (!TextUtils.isEmpty(lang)) {
                Locale loc = Locale.forLanguageTag(lang);
                ttsEngine.setLanguage(loc);
            } else {
                ttsEngine.setLanguage(Locale.getDefault());
            }
            int res = ttsEngine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
            if (res != TextToSpeech.SUCCESS) {
                onTtsUtteranceFinished(utteranceId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "speakTextInternal failed: " + t.getMessage());
            onTtsUtteranceFinished(utteranceId);
        }
    }

    public static void stopSpeaking() {
        activeTtsUtteranceId = null;
        notifyTtsEnded();
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                pendingTtsText = null;
                pendingTtsLang = null;
                if (ttsEngine != null) {
                    try {
                        ttsEngine.stop();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    /**
     * Releases any active {@link SpeechRecognizer} and {@link TextToSpeech} instances
     * and clears pending voice callbacks. Null-safe and idempotent.
     */
    public static void shutdown() {
        Looper main = Looper.getMainLooper();
        if (main == null || Looper.myLooper() == main) {
            shutdownInternal();
        } else {
            mainHandler().post(new Runnable() {
                @Override
                public void run() {
                    shutdownInternal();
                }
            });
        }
    }

    static void shutdownInternal() {
        clearPendingCallbacks();
        resetSessionState();
        destroyRecognizerInternal();
        shutdownTtsInternal();
        notifySttEnded(null);
    }

    private static void shutdownTtsInternal() {
        ttsGeneration++;
        ttsReady = false;
        pendingTtsText = null;
        pendingTtsLang = null;
        activeTtsUtteranceId = null;
        TextToSpeech engine = ttsEngine;
        ttsEngine = null;
        if (engine != null) {
            shutdownTtsEngine(engine);
        }
        notifyTtsEnded();
    }

    private static void shutdownTtsEngine(final TextToSpeech engine) {
        releaseQuietly(new Runnable() {
            @Override
            public void run() {
                engine.stop();
            }
        }, new Runnable() {
            @Override
            public void run() {
                engine.shutdown();
            }
        });
    }

    static int getTtsGenerationForTest() {
        return ttsGeneration;
    }

    static boolean isTtsReadyForTest() {
        return ttsReady;
    }

    static void seedPendingTtsForTest(String text, String lang) {
        ttsGeneration++;
        ttsReady = false;
        pendingTtsText = text;
        pendingTtsLang = lang;
    }

    static void seedActiveUtteranceForTest(String utteranceId) {
        activeTtsUtteranceId = utteranceId;
    }

    static VoiceLeaseCallbacks setLeaseCallbacksForTest(VoiceLeaseCallbacks cb) {
        VoiceLeaseCallbacks prev = leaseCallbacks;
        leaseCallbacks = cb;
        return prev;
    }
}
