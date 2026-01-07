package com.example.smarthomeui.smarthome.service;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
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
 * VADWakeWordService - Voice Activity Detection + Wake Word Detection
 * 
 * Cách hoạt động:
 * 1. Liên tục lắng nghe bằng AudioRecord (không beep)
 * 2. Khi phát hiện có tiếng nói (amplitude cao) → bật SpeechRecognizer
 * 3. Check kết quả có chứa wake word không
 * 4. Nếu có → broadcast để mở VoiceAssistant
 * 5. Nếu không → quay lại chế độ VAD
 * 
 * Ưu điểm: Không cần API key, giảm beep đáng kể
 */
public class VADWakeWordService extends Service {

    private static final String TAG = "VADWakeWord";
    private static final String CHANNEL_ID = "wake_word_channel";
    private static final int NOTIFICATION_ID = 1001;

    // === WAKE WORDS - Chỉ dùng "hey smart home" ===
    private static final String[] WAKE_WORDS = {
            "hey smart home", "hei smart home", "hey smarthome",
            "hey home", "hei home"
    };

    // Broadcast action
    public static final String ACTION_WAKE_WORD_DETECTED = "com.smarthome.WAKE_WORD_DETECTED";
    public static final String EXTRA_COMMAND = "command";

    // Audio recording parameters
    private static final int SAMPLE_RATE = 16000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    
    // VAD parameters - ngưỡng để detect tiếng nói
    private static final int SILENCE_THRESHOLD = 1500; // Amplitude threshold
    private static final int VOICE_DETECTION_FRAMES = 3; // Số frame liên tiếp có tiếng nói

    private AudioRecord audioRecord;
    private SpeechRecognizer recognizer;
    private final Handler handler = new Handler(Looper.getMainLooper());
    
    private boolean isRunning = false;
    private boolean isRecognizing = false;
    private Thread vadThread;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "VADWakeWordService onCreate");
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "VADWakeWordService onStartCommand");
        startForeground(NOTIFICATION_ID, createNotification());
        
        isRunning = true;
        startVADListening();
        
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "VADWakeWordService onDestroy");
        isRunning = false;
        stopVADListening();
        stopSpeechRecognizer();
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
            channel.setDescription("Đang lắng nghe \"Hey Smart Home\"");
            channel.setShowBadge(false);
            channel.setSound(null, null); // Không phát âm thanh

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
                .setContentText("Nói \"Hey Smart Home\" để ra lệnh")
                .setSmallIcon(R.drawable.ic_mic)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSound(null) // Không phát âm thanh
                .build();
    }

    /**
     * Bắt đầu lắng nghe bằng AudioRecord (VAD mode)
     * Không gây beep vì không dùng SpeechRecognizer liên tục
     */
    private void startVADListening() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "No RECORD_AUDIO permission");
            return;
        }

        int bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        
        try {
            audioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize * 2
            );

            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize");
                return;
            }

            audioRecord.startRecording();
            Log.d(TAG, "VAD listening started");

            // Thread để liên tục đọc audio và detect voice
            vadThread = new Thread(() -> {
                short[] buffer = new short[bufferSize];
                int consecutiveVoiceFrames = 0;

                while (isRunning && !isRecognizing) {
                    int read = audioRecord.read(buffer, 0, buffer.length);
                    if (read > 0) {
                        // Tính amplitude trung bình
                        long sum = 0;
                        for (int i = 0; i < read; i++) {
                            sum += Math.abs(buffer[i]);
                        }
                        int amplitude = (int) (sum / read);

                        if (amplitude > SILENCE_THRESHOLD) {
                            consecutiveVoiceFrames++;
                            if (consecutiveVoiceFrames >= VOICE_DETECTION_FRAMES) {
                                Log.d(TAG, "🎤 Voice detected! Amplitude: " + amplitude);
                                // Phát hiện có tiếng nói, chuyển sang Speech Recognition
                                handler.post(this::startSpeechRecognition);
                                consecutiveVoiceFrames = 0;
                                break; // Thoát loop, đợi recognition xong
                            }
                        } else {
                            consecutiveVoiceFrames = 0;
                        }
                    }
                    
                    try {
                        Thread.sleep(50); // Check mỗi 50ms
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            });
            vadThread.start();

        } catch (Exception e) {
            Log.e(TAG, "Error starting VAD", e);
        }
    }

    private void stopVADListening() {
        if (vadThread != null) {
            vadThread.interrupt();
            vadThread = null;
        }
        if (audioRecord != null) {
            try {
                audioRecord.stop();
                audioRecord.release();
            } catch (Exception e) {
                Log.e(TAG, "Error stopping AudioRecord", e);
            }
            audioRecord = null;
        }
    }

    /**
     * Bật SpeechRecognizer để nhận dạng wake word
     * Chỉ chạy trong thời gian ngắn, giảm beep
     */
    private void startSpeechRecognition() {
        if (isRecognizing) return;
        isRecognizing = true;
        
        stopVADListening(); // Tạm dừng VAD

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.e(TAG, "Speech recognition not available");
            restartVAD();
            return;
        }

        recognizer = SpeechRecognizer.createSpeechRecognizer(this);
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                Log.d(TAG, "SpeechRecognizer ready");
            }

            @Override
            public void onBeginningOfSpeech() {}

            @Override
            public void onRmsChanged(float rmsdB) {}

            @Override
            public void onBufferReceived(byte[] buffer) {}

            @Override
            public void onEndOfSpeech() {
                Log.d(TAG, "Speech ended");
            }

            @Override
            public void onError(int error) {
                Log.d(TAG, "Recognition error: " + error);
                restartVAD();
            }

            @Override
            public void onResults(Bundle results) {
                ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (matches != null && !matches.isEmpty()) {
                    String spokenText = matches.get(0);
                    Log.d(TAG, "Heard: " + spokenText);
                    checkForWakeWord(spokenText);
                }
                restartVAD();
            }

            @Override
            public void onPartialResults(Bundle partialResults) {}

            @Override
            public void onEvent(int eventType, Bundle params) {}
        });

        Intent intent = new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "vi-VN");
        intent.putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        // Timeout ngắn để giảm thời gian beep
        intent.putExtra(android.speech.RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500);
        intent.putExtra(android.speech.RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000);

        recognizer.startListening(intent);
        Log.d(TAG, "SpeechRecognizer started");

        // Timeout - nếu sau 5s không có kết quả thì restart VAD
        handler.postDelayed(() -> {
            if (isRecognizing) {
                Log.d(TAG, "Recognition timeout");
                restartVAD();
            }
        }, 5000);
    }

    private void stopSpeechRecognizer() {
        if (recognizer != null) {
            try {
                recognizer.cancel();
                recognizer.destroy();
            } catch (Exception e) {
                Log.e(TAG, "Error stopping recognizer", e);
            }
            recognizer = null;
        }
    }

    private void restartVAD() {
        stopSpeechRecognizer();
        isRecognizing = false;
        
        // Delay trước khi restart VAD
        handler.postDelayed(() -> {
            if (isRunning) {
                startVADListening();
            }
        }, 500);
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

                broadcastWakeWordDetected(command);
                return;
            }
        }

        Log.d(TAG, "No wake word in: " + spokenText);
    }

    private void broadcastWakeWordDetected(String command) {
        Intent intent = new Intent(ACTION_WAKE_WORD_DETECTED);
        intent.putExtra(EXTRA_COMMAND, command);
        intent.setPackage(getPackageName());
        sendBroadcast(intent);
        Log.d(TAG, "Broadcasted wake word detection");
    }
}
