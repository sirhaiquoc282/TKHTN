package com.example.smarthomeui.smarthome.network;

import android.content.Context;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.logging.HttpLoggingInterceptor;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;

public class ApiClient {
  
    // Lưu ý: Retrofit yêu cầu base URL phải kết thúc bằng "/"
    private static final String BASE_URL = "https://noninfecting-epifania-doubtfully.ngrok-free.dev/";
    
    // Gemini Chatbot now integrated in backend - use same URL
    // Endpoint: POST /api/assistant
    private static final String GEMINI_BASE_URL = BASE_URL;

    private static Retrofit authedRetrofit;
    private static Retrofit noAuthRetrofit;
    private static Retrofit geminiRetrofit;

    private static Gson buildGson() {
        return new GsonBuilder()
                .serializeNulls()
                .registerTypeAdapter(com.example.smarthomeui.smarthome.network.HouseListWrap.class,
                        new com.example.smarthomeui.smarthome.network.HouseListWrap.Deserializer())
                .registerTypeAdapter(com.example.smarthomeui.smarthome.network.RoomsByHouseWrap.class,
                        new com.example.smarthomeui.smarthome.network.RoomsByHouseWrap.Deserializer())
                .registerTypeAdapter(com.example.smarthomeui.smarthome.network.RoomListWrap.class,
                        new com.example.smarthomeui.smarthome.network.RoomListWrap.Deserializer())
                .registerTypeAdapter(com.example.smarthomeui.smarthome.network.DeviceListWrap.class,
                        new com.example.smarthomeui.smarthome.network.DeviceListWrap.Deserializer())
                .create();
    }

    /** Reset cache của noAuthRetrofit (dùng khi cần thay đổi base URL) */
    public static void resetNoAuthClient() {
        noAuthRetrofit = null;
    }
    
    /** Reset cache của authedRetrofit */
    public static void resetAuthedClient() {
        authedRetrofit = null;
    }

    /** Retrofit KHÔNG auth (login/register) */
    public static Retrofit getClientNoAuth() {
        if (noAuthRetrofit == null) {
            // Thêm logging interceptor để debug
            HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor(message -> {
                android.util.Log.d("API_LOG_NO_AUTH", message);
            });
            loggingInterceptor.setLevel(HttpLoggingInterceptor.Level.BODY);
            
            // Thêm interceptor để xử lý ngrok header và logging
            OkHttpClient client = new OkHttpClient.Builder()
                    .addInterceptor(loggingInterceptor)
                    .addInterceptor((Interceptor) chain -> {
                        Request originalRequest = chain.request();
                        // Log URL để debug 404
                        android.util.Log.d("API_LOG_NO_AUTH", "Request URL: " + originalRequest.url());
                        android.util.Log.d("API_LOG_NO_AUTH", "Request method: " + originalRequest.method());
                        
                        Request.Builder requestBuilder = originalRequest.newBuilder()
                                .addHeader("ngrok-skip-browser-warning", "true")
                                .addHeader("Accept", "application/json");
                        
                        // Chỉ thêm Content-Type cho POST/PUT/PATCH requests
                        String method = originalRequest.method();
                        if (("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) 
                                && originalRequest.header("Content-Type") == null) {
                            requestBuilder.addHeader("Content-Type", "application/json");
                        }
                        
                        Request newRequest = requestBuilder.build();
                        return chain.proceed(newRequest);
                    })
                    .build();
            noAuthRetrofit = new Retrofit.Builder()
                    .baseUrl(BASE_URL)
                    .addConverterFactory(GsonConverterFactory.create(buildGson()))
                    .client(client)
                    .build();
        }
        return noAuthRetrofit;
    }

    /** Retrofit CÓ auth: tự gắn Bearer token từ UserManager */
    public static Retrofit getClient(Context ctx) {
        if (authedRetrofit == null) {
            // Thêm logging interceptor để xem request/response
            HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor(message -> {
                android.util.Log.d("API_LOG", message);
            });
            loggingInterceptor.setLevel(HttpLoggingInterceptor.Level.BODY);

            OkHttpClient client = new OkHttpClient.Builder()
                    .addInterceptor(loggingInterceptor) // Thêm logger
                    .addInterceptor((Interceptor) chain -> {
                        Request req = chain.request();
                        Request.Builder requestBuilder = req.newBuilder()
                                .addHeader("ngrok-skip-browser-warning", "true")
                                .addHeader("Accept", "application/json");
                        
                        // Chỉ thêm Content-Type cho POST/PUT/PATCH requests (Retrofit tự thêm cho body requests)
                        String method = req.method();
                        if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                            // Chỉ thêm nếu chưa có Content-Type
                            if (req.header("Content-Type") == null) {
                                requestBuilder.addHeader("Content-Type", "application/json");
                            }
                        }
                        
                        // Đọc token mới từ UserManager mỗi request (đảm bảo luôn có token mới nhất)
                        String token = new com.example.smarthomeui.smarthome.utils.UserManager(
                                ctx.getApplicationContext()).getAccessToken();
                        if (token != null && !token.isEmpty()) {
                            requestBuilder.addHeader("Authorization",
                                    token.startsWith("Bearer ") ? token : ("Bearer " + token));
                        }
                        
                        req = requestBuilder.build();
                        return chain.proceed(req);
                    })
                    .build();

            authedRetrofit = new Retrofit.Builder()
                    .baseUrl(BASE_URL)
                    .addConverterFactory(GsonConverterFactory.create(buildGson()))
                    .client(client)
                    .build();
        }
        return authedRetrofit;
    }
    
    /** Retrofit for Gemini Chatbot (no auth needed) */
    public static Retrofit getGeminiClient() {
        if (geminiRetrofit == null) {
            HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor(message -> {
                android.util.Log.d("GEMINI_API", message);
            });
            loggingInterceptor.setLevel(HttpLoggingInterceptor.Level.BODY);
            
            OkHttpClient client = new OkHttpClient.Builder()
                    .addInterceptor(loggingInterceptor)
                    .addInterceptor((Interceptor) chain -> {
                        Request originalRequest = chain.request();
                        Request.Builder requestBuilder = originalRequest.newBuilder()
                                .addHeader("ngrok-skip-browser-warning", "true")
                                .addHeader("Accept", "application/json");
                        
                        // Chỉ thêm Content-Type cho POST/PUT/PATCH requests
                        String method = originalRequest.method();
                        if (("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) 
                                && originalRequest.header("Content-Type") == null) {
                            requestBuilder.addHeader("Content-Type", "application/json");
                        }
                        
                        Request newRequest = requestBuilder.build();
                        return chain.proceed(newRequest);
                    })
                    .build();
            
            geminiRetrofit = new Retrofit.Builder()
                    .baseUrl(GEMINI_BASE_URL)
                    .addConverterFactory(GsonConverterFactory.create())
                    .client(client)
                    .build();
        }
        return geminiRetrofit;
    }
}
