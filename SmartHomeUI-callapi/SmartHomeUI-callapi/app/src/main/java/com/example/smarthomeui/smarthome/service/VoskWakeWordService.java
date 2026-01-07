package com.example.smarthomeui.smarthome.service;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;

import com.example.smarthomeui.R;
import com.example.smarthomeui.smarthome.ui.activity.HouseListActivity;

import org.json.JSONException;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;
import org.vosk.android.StorageService;

import java.io.IOException;

/**
 * VoskWakeWordService - Offline Wake Word Detection using Vosk
 * 
 * Vosk là thư viện speech recognition open source, miễn phí
 * Chạy hoàn toàn offline, không beep, không cần API key
 * 
 * Wake word: "hey smart home"
 */
public class VoskWakeWordService extends Service implements RecognitionListener {

    private static final String TAG = "VoskWakeWord";
    private static final String CHANNEL_ID = "vosk_wake_word_channel";
    private static final int NOTIFICATION_ID = 1002;

    // Wake word variants - Thêm nhiều biến thể để tăng độ nhạy
    private static final String[] WAKE_WORD_VARIANTS = {
            "hey smart home", "hei smart home", "hey smarthome",
            "hey home", "hi smart home", "smart home", "ok smart home",
            "hello smart home", "hey siri home", "hey barty home"
    };

    // Grammar for Vosk - Giới hạn từ điển giúp nhận diện cực nhạy
    private static final String VOSK_GRAMMAR = "[\"hey smart home\", \"smart home\", \"hey home\", \"hi smart home\", \"ok smart home\", \"hello smart home\", \"[unknown]\"]";

    private long lastBroadcastTime = 0;
    private static final long DEBOUNCE_MS = 5000; // 5 seconds ignore after first detection

    // Mic Handoff Actions
    public static final String ACTION_PAUSE_WAKE_WORD = "com.smarthome.PAUSE_WAKE_WORD";
    public static final String ACTION_RESUME_WAKE_WORD = "com.smarthome.RESUME_WAKE_WORD";
    public static final String ACTION_WAKE_WORD_DETECTED = "com.smarthome.VOSK_WAKE_WORD_DETECTED";
    public static final String EXTRA_COMMAND = "command";

    private Model model;
    private SpeechService speechService;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean isModelReady = false;
    private boolean isPausedByAssistant = false;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "VoskWakeWordService onCreate");
        createNotificationChannel();
        registerMicHandoffReceiver();
    }

    private void registerMicHandoffReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_PAUSE_WAKE_WORD);
        filter.addAction(ACTION_RESUME_WAKE_WORD);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(micHandoffReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(micHandoffReceiver, filter);
        }
    }

    private final BroadcastReceiver micHandoffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_PAUSE_WAKE_WORD.equals(action)) {
                Log.d(TAG, "Mic Handoff RECEIVED: PAUSE requested from Assistant");
                isPausedByAssistant = true;
                stopListening();
                updateNotification("Trợ lý ảo đang sử dụng microphone...");
            } else if (ACTION_RESUME_WAKE_WORD.equals(action)) {
                Log.d(TAG, "Mic Handoff RECEIVED: RESUME requested from Assistant");
                isPausedByAssistant = false;
                if (isModelReady) {
                    startListening();
                    updateNotification("Nói \"Hey Smart Home\" để ra lệnh");
                }
            }
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "VoskWakeWordService onStartCommand");
        startForeground(NOTIFICATION_ID, createNotification("Đang chạy ngầm để nghe lệnh..."));

        // Load Vosk model
        initModel();

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "VoskWakeWordService onDestroy");
        unregisterReceiver(micHandoffReceiver);
        stopListening();
        if (model != null) {
            model.close();
        }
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
                    "Vosk Wake Word",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Đang lắng nghe \"Hey Smart Home\"");
            channel.setShowBadge(false);
            channel.setSound(null, null);

            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification createNotification(String text) {
        Intent notificationIntent = new Intent(this, HouseListActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, notificationIntent,
                PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Smart Home Voice")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSound(null)
                .build();
    }

    private void updateNotification(String text) {
        Log.d(TAG, "Updating notification: " + text);
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, createNotification(text));
        }
    }

    private void initModel() {
        Log.d(TAG, "Initializing Vosk model from assets/model...");
        // Cố gắng load trực tiếp hoặc dùng StorageService
        // Trên Vosk-android, StorageService vẫn là cách khuyên dùng để trích xuất assets ra FilesDir
        StorageService.unpack(this, "model", "model",
                (model) -> {
                    this.model = model;
                    isModelReady = true;
                    Log.d(TAG, "🎉 Vosk model loaded successfully!");
                    handler.post(() -> {
                        updateNotification("Nói \"Hey Smart Home\" để ra lệnh");
                    });
                    startListening();
                },
                (exception) -> {
                    Log.e(TAG, "❌ Failed to load model: " + exception.getMessage());
                    handler.post(() -> {
                        updateNotification("Lỗi tải model: " + exception.getMessage());
                    });
                }
        );
    }

    private void startListening() {
        if (isPausedByAssistant) {
            Log.d(TAG, "Skipping startListening() because it is paused by Assistant");
            return;
        }

        if (!isModelReady || model == null) {
            Log.e(TAG, "Model not ready");
            return;
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "No RECORD_AUDIO permission");
            return;
        }

        try {
            // Sử dụng GRAMMAR để tăng độ nhạy gấp nhiều lần
            Recognizer recognizer = new Recognizer(model, 16000.0f, VOSK_GRAMMAR);
            speechService = new SpeechService(recognizer, 16000.0f);
            speechService.startListening(this);
            Log.d(TAG, "Vosk listening started with Grammar (High Sensitivity)");
        } catch (IOException e) {
            Log.e(TAG, "Error starting Vosk: " + e.getMessage());
        }
    }

    private void stopListening() {
        if (speechService != null) {
            speechService.stop();
            speechService.shutdown();
            speechService = null;
        }
    }

    // === RecognitionListener callbacks ===

    @Override
    public void onPartialResult(String hypothesis) {
        // Partial result - check for wake word
        String text = extractText(hypothesis);
        if (!text.isEmpty()) {
            Log.d(TAG, "Partial: " + text);
            checkWakeWord(text);
        }
    }

    @Override
    public void onResult(String hypothesis) {
        // Final result
        String text = extractText(hypothesis);
        if (!text.isEmpty()) {
            Log.d(TAG, "Result: " + text);
            checkWakeWord(text);
        }
    }

    @Override
    public void onFinalResult(String hypothesis) {
        // Session ended
        String text = extractText(hypothesis);
        if (!text.isEmpty()) {
            Log.d(TAG, "Final: " + text);
            checkWakeWord(text);
        }
    }

    @Override
    public void onError(Exception e) {
        Log.e(TAG, "Vosk error: " + e.getMessage());
        // Retry after delay
        handler.postDelayed(this::startListening, 1000);
    }

    @Override
    public void onTimeout() {
        Log.d(TAG, "Vosk timeout - restarting");
        startListening();
    }

    private String extractText(String hypothesis) {
        // Log.d(TAG, "Raw Hypothesis: " + hypothesis);
        try {
            JSONObject json = new JSONObject(hypothesis);
            if (json.has("text")) {
                return json.getString("text").toLowerCase().trim();
            }
            if (json.has("partial")) {
                return json.getString("partial").toLowerCase().trim();
            }
        } catch (JSONException e) {
            Log.e(TAG, "JSON Parse error: " + e.getMessage());
        }
        return "";
    }

    private void checkWakeWord(String text) {
        long currentTime = System.currentTimeMillis();
        if (currentTime - lastBroadcastTime < DEBOUNCE_MS) {
            // Vẫn trong thời gian "điếc" tạm thời để tránh spam
            return;
        }

        Log.d(TAG, "Vosk heard: [" + text + "]");
        
        for (String wakeWord : WAKE_WORD_VARIANTS) {
            if (text.contains(wakeWord)) {
                Log.d(TAG, "🎉 Wake word detected!!: " + wakeWord);
                lastBroadcastTime = currentTime; // Đánh dấu thời điểm phát hiện

                String command = "";
                int pos = text.indexOf(wakeWord);
                int afterWakeWord = pos + wakeWord.length();
                if (afterWakeWord < text.length()) {
                    command = text.substring(afterWakeWord).trim();
                }

                broadcastWakeWord(command);
                return;
            }
        }
    }

    private void broadcastWakeWord(String command) {
        Log.d(TAG, "Sending broadcast for wake word. Command length: " + (command != null ? command.length() : 0));
        Intent intent = new Intent(ACTION_WAKE_WORD_DETECTED);
        intent.putExtra(EXTRA_COMMAND, command);
        intent.setPackage(getPackageName());
        sendBroadcast(intent);
    }
}
