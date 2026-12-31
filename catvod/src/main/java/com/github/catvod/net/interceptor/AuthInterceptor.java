package com.github.catvod.net.interceptor;

import androidx.annotation.NonNull;

import com.github.catvod.utils.Auth;
import com.google.common.net.HttpHeaders;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

public class AuthInterceptor implements Interceptor {

    // Remembered URL user-info credentials expire instead of living for
    // the whole process: a rotated password must not keep answering 401
    // challenges (and failing them) for every later segment request.
    // The TTL is sliding: a fresh user-info sighting renews the entry,
    // and so does a 401 retry that the remembered credential actually
    // passes. Renewing only on sighting made the credential vanish
    // mid-stream once a long live session outlived the TTL (segments
    // carry no user-info of their own), manufacturing a stall at the
    // cliff; a retry that still gets 401 does not renew, so a rotated
    // password still expires.
    private static final long USER_TTL_MS = 15 * 60 * 1000L;

    private final ConcurrentHashMap<String, UserEntry> userMap;

    public AuthInterceptor() {
        userMap = new ConcurrentHashMap<>();
    }

    public void clear() {
        userMap.clear();
    }

    @NonNull
    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = check(chain.request());
        Response response = chain.proceed(request);
        if (response.code() != 401) return response;
        String host = request.url().host();
        String user = request.url().uri().getUserInfo();
        UserEntry remembered = null;
        if (user == null) {
            UserEntry entry = userMap.get(host);
            if (entry != null && System.currentTimeMillis() - entry.seenAtMs() <= USER_TTL_MS) {
                user = entry.user();
                remembered = entry;
            } else if (entry != null) {
                userMap.remove(host, entry);
            }
        }
        if (user == null) return response;
        response.close();
        String header = response.header(HttpHeaders.WWW_AUTHENTICATE);
        String auth = digest(header) ? Auth.digest(user, header, request) : Auth.basic(user);
        Response retry = chain.proceed(request.newBuilder().header(HttpHeaders.AUTHORIZATION, auth).build());
        // Sliding renewal only when the remembered credential passed
        // the challenge; replace() renews that exact entry, never a
        // cleared or fresher one.
        if (remembered != null && retry.code() != 401) {
            userMap.replace(host, remembered,
                    new UserEntry(remembered.user(), System.currentTimeMillis()));
        }
        return retry;
    }

    private boolean digest(String header) {
        return header != null && header.startsWith("Digest");
    }

    private Request check(Request request) {
        URI uri = request.url().uri();
        if (uri.getUserInfo() == null) return request;
        userMap.put(request.url().host(),
                new UserEntry(uri.getUserInfo(), System.currentTimeMillis()));
        // Never overwrite an Authorization header the caller set itself.
        if (request.header(HttpHeaders.AUTHORIZATION) != null) return request;
        return request.newBuilder().header(HttpHeaders.AUTHORIZATION, Auth.basic(uri.getUserInfo())).build();
    }

    private record UserEntry(String user, long seenAtMs) {
    }
}
