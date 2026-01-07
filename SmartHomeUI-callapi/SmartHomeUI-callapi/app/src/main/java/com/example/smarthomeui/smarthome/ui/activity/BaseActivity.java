package com.example.smarthomeui.smarthome.ui.activity;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.example.smarthomeui.smarthome.network.Api;
import com.example.smarthomeui.smarthome.network.ApiClient;
import com.example.smarthomeui.smarthome.network.ProfileResponse;
import com.example.smarthomeui.smarthome.service.VoskWakeWordService;
import com.example.smarthomeui.smarthome.ui.bottomsheet.VoiceAssistantBottomSheet;
import com.example.smarthomeui.smarthome.utils.UserManager;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * Base Activity để kiểm tra session và tự động đăng xuất khi token hết hạn
 * Cũng xử lý wake word detection để mở VoiceAssistantBottomSheet
 */
public abstract class BaseActivity extends AppCompatActivity {

    private UserManager userManager;
    
    // === VOSK WAKE WORD RECEIVER ===
    private BroadcastReceiver wakeWordReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (VoskWakeWordService.ACTION_WAKE_WORD_DETECTED.equals(intent.getAction())) {
                String command = intent.getStringExtra(VoskWakeWordService.EXTRA_COMMAND);
                android.util.Log.d("BaseActivity", "Vosk wake word detected! Command: " + command);
                
                // Mở VoiceAssistantBottomSheet
                openVoiceAssistant(command);
            }
        }
    };
    
    /**
     * Gửi broadcast tới Vosk Service để dừng/chạy mic
     */
    protected void notifyVoskService(boolean pause) {
        try {
            Intent intent = new Intent(pause ? 
                VoskWakeWordService.ACTION_PAUSE_WAKE_WORD : 
                VoskWakeWordService.ACTION_RESUME_WAKE_WORD);
            intent.setPackage(getPackageName());
            sendBroadcast(intent);
            android.util.Log.d("BaseActivity", "Notified Vosk Service from Activity: " + (pause ? "PAUSE" : "RESUME"));
        } catch (Exception e) {
            android.util.Log.e("BaseActivity", "Error notifying Vosk service", e);
        }
    }
    
    /**
     * Mở VoiceAssistantBottomSheet khi wake word được phát hiện
     */
    protected void openVoiceAssistant(String prefilledCommand) {
        try {
            // KIỂM TRA CHỐNG TRÙNG LẶP: Nếu đang mở rồi thì không mở thêm cái nữa
            if (getSupportFragmentManager().findFragmentByTag("VoiceAssistant") != null) {
                android.util.Log.d("BaseActivity", "Voice Assistant is already open, ignoring request.");
                return;
            }

            // DỪNG VOSK NGAY LẬP TỨC từ level Activity để giải phóng Mic nhanh nhất
            notifyVoskService(true);

            VoiceAssistantBottomSheet sheet = new VoiceAssistantBottomSheet();
            
            // Truyền command vào nếu có (từ Vosk sẽ có phần lệnh sau wake word)
            Bundle args = new Bundle();
            if (prefilledCommand != null && !prefilledCommand.isEmpty()) {
                args.putString("prefilled_command", prefilledCommand);
            } else {
                // Đánh dấu là được mở từ wake word để tự động start listening
                args.putBoolean("from_wake_word", true);
            }
            sheet.setArguments(args);
            
            sheet.show(getSupportFragmentManager(), "VoiceAssistant");
        } catch (Exception e) {
            android.util.Log.e("BaseActivity", "Error opening voice assistant", e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        userManager = new UserManager(this);
        
        // Register wake word receiver (for Vosk service)
        IntentFilter filter = new IntentFilter(VoskWakeWordService.ACTION_WAKE_WORD_DETECTED);
        ContextCompat.registerReceiver(
                this,
                wakeWordReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
        );
    }
    
    @Override
    protected void onDestroy() {
        super.onDestroy();
        // Unregister wake word receiver
        try {
            unregisterReceiver(wakeWordReceiver);
        } catch (Exception e) {
            // Ignore
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkSessionValidity();
    }

    /**
     * Kiểm tra tính hợp lệ của session
     * Tự động đăng xuất và chuyển về LoginActivity nếu token hết hạn
     */
    private void checkSessionValidity() {
        // Bỏ qua kiểm tra cho LoginActivity và RegisterActivity
        String className = this.getClass().getSimpleName();
        if ("LoginActivity".equals(className) || "RegisterActivity".equals(className) || "MainActivity".equals(className)) {
            return;
        }

        if (!userManager.isLoggedIn()) {
            Toast.makeText(this, "Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.", Toast.LENGTH_LONG).show();
            redirectToLogin();
            return;
        }

        if (userManager.isTokenExpiringSoon()) {
            Toast.makeText(this, "Phiên đăng nhập sắp hết hạn.", Toast.LENGTH_SHORT).show();
        }
    }

    /** Chuyển hướng về màn hình đăng nhập */
    protected void redirectToLogin() {
        Intent intent = new Intent(this, LoginActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(intent);
        finish();
    }

    /** Đăng xuất user và chuyển về LoginActivity */
    protected void logout() {
        userManager.logout();
        Toast.makeText(this, "Đã đăng xuất thành công.", Toast.LENGTH_SHORT).show();
        redirectToLogin();
    }

    /** Lấy UserManager instance */
    protected UserManager getUserManager() { return userManager; }

    /** Lấy access token hiện tại */
    protected String getAccessToken() { return userManager.getAccessToken(); }

    /** Lấy email hiện tại */
    protected String getCurrentUserEmail() { return userManager.getUserEmail(); }

    /** Lấy role hiện tại */
    protected String getCurrentUserRole() { return userManager.getUserRole(); }

    /**
     * Gọi API lấy thông tin profile của user hiện tại
     * SỬA: dùng ApiClient.getClient(this) và Api.getProfile() không header
     */
    protected void getUserProfile(Callback<ProfileResponse> callback) {
        String token = getAccessToken();
        if (token != null && !token.isEmpty()) {
            Api apiService = ApiClient.getClient(this).create(Api.class);
            apiService.getProfile().enqueue(callback);

        } else {
            logout();
        }
    }

    /**
     * Gọi API lấy profile và xử lý response tự động
     */
    protected void getUserProfile(ProfileSuccessCallback onSuccess, ProfileErrorCallback onError) {
        getUserProfile(new Callback<ProfileResponse>() {
            @Override
            public void onResponse(Call<ProfileResponse> call, Response<ProfileResponse> response) {
                if (response.isSuccessful() && response.body() != null) {
                    ProfileResponse profileResponse = response.body();
                    if (profileResponse.isSuccess() && profileResponse.getData() != null) {
                        onSuccess.onSuccess(profileResponse.getData());
                    } else {
                        onError.onError(profileResponse.getMessage() != null ?
                                profileResponse.getMessage() : "Không thể lấy thông tin profile");
                    }
                } else {
                    onError.onError("Lỗi server khi lấy thông tin profile");
                }
            }

            @Override
            public void onFailure(Call<ProfileResponse> call, Throwable t) {
                onError.onError("Lỗi kết nối: " + t.getMessage());
            }
        });
    }

    // Interfaces cho callback
    public interface ProfileSuccessCallback {
        void onSuccess(ProfileResponse.UserProfile profile);
    }

    public interface ProfileErrorCallback {
        void onError(String errorMessage);
    }
}
