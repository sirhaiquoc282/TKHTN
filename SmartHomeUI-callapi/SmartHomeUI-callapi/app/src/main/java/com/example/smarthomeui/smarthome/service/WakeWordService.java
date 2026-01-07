package com.example.smarthomeui.smarthome.service;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.SpeechRecognizer;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;

import com.example.smarthomeui.R;
import com.example.smarthomeui.smarthome.ui.activity.HouseListActivity;

import java.util.ArrayList;

/**
 * WakeWordService - Service chạy ngầm liên tục lắng nghe từ đánh thức
 * Khi nghe thấy "Ơi nhà thông minh" hoặc các wake word khác,
 * sẽ broadcast để mở VoiceAssistantBottomSheet
 */
public class WakeWordService extends Service {

    private static final String TAG = "WakeWordService";
    private static final String CHANNEL_ID = "wake_word_channel";
    private static final int NOTIFICATION_ID = 1001;

    // === WAKE WORDS - Các từ đánh thức trợ lý ===
    private static final String[] WAKE_WORDS = {
            "ơi nhà thông minh", "oi nha thong minh",
            "hey smart home", "hei smart home",
            "ok nhà", "ô kê nhà", "okay nhà",
            "này nhà", "nay nha",
            "smart home ơi", "smart home oi",
            "nhà thông minh", "nha thong minh"
    };

    // Broadcast action khi detect wake word
    public static final String ACTION_WAKE_WORD_DETECTED = "com.smarthome.WAKE_WORD_DETECTED";
    public static final String EXTRA_COMMAND = "command";

    private SpeechRecognizer recognizer;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean isListening = false;
    private boolean shouldContinue = true;

    // Restart delay sau mỗi lần lắng nghe
    private static final long RESTART_DELAY_MS = 500;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "WakeWordService onCreate");
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "WakeWordService onStartCommand");

        // Start as foreground service
        startForeground(NOTIFICATION_ID, createNotification());

        // Bắt đầu lắng nghe
        shouldContinue = true;
        startListeningForWakeWord();

        return START_STICKY; // Tự restart nếu bị kill
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "WakeWordService onDestroy");
        shouldContinue = false;
        stopListening();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Wake Word Listener",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Đang lắng nghe từ đánh thức \"Ơi nhà thông minh\"");
            channel.setShowBadge(false);

            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification createNotification() {
        Intent notificationIntent = new Intent(this, HouseListActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, notificationIntent,
                PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Smart Home đang lắng nghe")
                .setContentText("Nói \"Ơi nhà thông minh\" để ra lệnh")
                .setSmallIcon(R.drawable.ic_mic)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private void startListeningForWakeWord() {
        if (!shouldContinue) return;

        // Kiểm tra permission
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "No RECORD_AUDIO permission");
            return;
        }

        // Kiểm tra speech recognition có sẵn không
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.e(TAG, "Speech recognition not available");
            return;
        }

        handler.post(() -> {
            try {
                stopListening(); // Cleanup cũ

                recognizer = SpeechRecognizer.createSpeechRecognizer(this);
                recognizer.setRecognitionListener(new RecognitionListener() {
                    @Override
                    public void onReadyForSpeech(Bundle params) {
                        isListening = true;
                        Log.d(TAG, "Ready for speech - listening for wake word...");
                    }

                    @Override
                    public void onBeginningOfSpeech() {
                        Log.d(TAG, "Speech started");
                    }

                    @Override
                    public void onRmsChanged(float rmsdB) {
                        // Có thể dùng để update UI nếu cần
                    }

                    @Override
                    public void onBufferReceived(byte[] buffer) {}

                    @Override
                    public void onEndOfSpeech() {
                        Log.d(TAG, "Speech ended");
                        isListening = false;
                    }

                    @Override
                    public void onError(int error) {
                        isListening = false;
                        Log.d(TAG, "Speech error: " + error + " - " + getErrorMessage(error));

                        // Restart sau delay (trừ khi là lỗi không phục hồi được)
                        if (shouldContinue && error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            handler.postDelayed(() -> startListeningForWakeWord(), RESTART_DELAY_MS);
                        }
                    }

                    @Override
                    public void onResults(Bundle results) {
                        isListening = false;
                        ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (matches != null && !matches.isEmpty()) {
                            String spokenText = matches.get(0);
                            Log.d(TAG, "Heard: " + spokenText);
                            checkForWakeWord(spokenText);
                        }

                        // Tiếp tục lắng nghe
                        if (shouldContinue) {
                            handler.postDelayed(() -> startListeningForWakeWord(), RESTART_DELAY_MS);
                        }
                    }

                    @Override
                    public void onPartialResults(Bundle partialResults) {
                        ArrayList<String> partial = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (partial != null && !partial.isEmpty()) {
                            Log.d(TAG, "Partial: " + partial.get(0));
                        }
                    }

                    @Override
                    public void onEvent(int eventType, Bundle params) {}
                });

                // Intent cho speech recognition tiếng Việt
                Intent intent = new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "vi-VN");
                intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN");
                intent.putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                intent.putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1);

                recognizer.startListening(intent);
                Log.d(TAG, "Started listening for wake word");

            } catch (Exception e) {
                Log.e(TAG, "Error starting recognition", e);
                // Retry
                if (shouldContinue) {
                    handler.postDelayed(() -> startListeningForWakeWord(), RESTART_DELAY_MS * 2);
                }
            }
        });
    }

    private void stopListening() {
        if (recognizer != null) {
            try {
                recognizer.cancel();
                recognizer.destroy();
            } catch (Exception e) {
                Log.e(TAG, "Error stopping recognizer", e);
            }
            recognizer = null;
            isListening = false;
        }
    }

    private void checkForWakeWord(String spokenText) {
        String textLower = spokenText.toLowerCase();

        for (String wakeWord : WAKE_WORDS) {
            int pos = textLower.indexOf(wakeWord);
            if (pos >= 0) {
                Log.d(TAG, "🎉 Wake word detected: " + wakeWord);

                // Lấy phần lệnh sau wake word
                String command = "";
                int afterWakeWord = pos + wakeWord.length();
                if (afterWakeWord < spokenText.length()) {
                    command = spokenText.substring(afterWakeWord).trim();
                }

                // Broadcast để mở VoiceAssistantBottomSheet
                broadcastWakeWordDetected(command);
                return;
            }
        }

        Log.d(TAG, "No wake word found in: " + spokenText);
    }

    private void broadcastWakeWordDetected(String command) {
        Intent intent = new Intent(ACTION_WAKE_WORD_DETECTED);
        intent.putExtra(EXTRA_COMMAND, command);
        intent.setPackage(getPackageName()); // Chỉ gửi trong app
        sendBroadcast(intent);
        Log.d(TAG, "Broadcasted wake word detection, command: " + command);
    }

    private String getErrorMessage(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_AUDIO: return "Audio recording error";
            case SpeechRecognizer.ERROR_CLIENT: return "Client error";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: return "Insufficient permissions";
            case SpeechRecognizer.ERROR_NETWORK: return "Network error";
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: return "Network timeout";
            case SpeechRecognizer.ERROR_NO_MATCH: return "No match";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: return "Recognizer busy";
            case SpeechRecognizer.ERROR_SERVER: return "Server error";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: return "Speech timeout";
            default: return "Unknown error: " + error;
        }
    }
}
