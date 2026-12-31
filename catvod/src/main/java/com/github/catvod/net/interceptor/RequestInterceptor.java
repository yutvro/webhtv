package com.github.catvod.net.interceptor;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Remembers the {@code auth} query parameter seen on a host (typically the
 * live playlist URL) and appends it to later same-host requests (the
 * segments) that carry no credential of their own.
 *
 * <p>Two guards against the stall cycle this used to cause: remembered
 * auth expires after {@link #AUTH_TTL_MS} instead of living for the whole
 * process, so a rotated/expired token is not appended forever; and a URL
 * that already carries its own signature/token parameters (or an
 * Authorization header) is left untouched, because appending a stale
 * {@code auth} next to a fresh signature makes some CDNs reject the
 * segment request outright.
 *
 * <p>The TTL is sliding, not fixed: a fresh {@code auth} sighting
 * (playlist refresh) renews the entry, and so does every successful
 * request that had the remembered auth spliced onto it. A fixed TTL
 * renewed only on sighting made the auth vanish mid-stream once a long
 * live session outlived it (segments carry no auth of their own, so
 * nothing re-sighted it), manufacturing a stall at the TTL cliff.
 * Spliced requests that fail (401/403/...) do not renew, so a token the
 * server has started rejecting still expires and stops being appended.
 */
public class RequestInterceptor implements Interceptor {

    private static final long AUTH_TTL_MS = 15 * 60 * 1000L;

    private static final Set<String> SIGNED_PARAMS = Set.of(
            "auth", "sign", "signature", "token", "tk", "key", "secret",
            "expires", "expire", "auth_key", "wssecret", "txsecret",
            "hdnts", "hdnea", "e", "sig");

    private final ConcurrentHashMap<String, AuthEntry> authMap;

    public RequestInterceptor() {
        authMap = new ConcurrentHashMap<>();
    }

    public void clear() {
        authMap.clear();
    }

    @NonNull
    @Override
    public Response intercept(@NonNull Chain chain) throws IOException {
        Request request = chain.request();
        Request.Builder builder = request.newBuilder();
        AuthEntry spliced = checkAuth(request, builder);
        Response response = chain.proceed(builder.build());
        // Sliding renewal: the remembered auth just proved itself on a
        // real request, so a long live session keeps it instead of
        // hitting the TTL cliff. replace() only renews the exact entry
        // that was spliced: a clear() or a fresher sighting in the
        // meantime is never overwritten or resurrected.
        if (spliced != null && response.code() < 400) {
            authMap.replace(request.url().host(), spliced,
                    new AuthEntry(spliced.auth, System.currentTimeMillis()));
        }
        return response;
    }

    /** @return the remembered entry spliced onto this request, or null. */
    private AuthEntry checkAuth(Request request, Request.Builder builder) {
        HttpUrl url = request.url();
        String host = url.host();
        String auth = url.queryParameter("auth");
        long now = System.currentTimeMillis();
        if (auth != null) {
            authMap.put(host, new AuthEntry(auth, now));
            return null;
        }
        AuthEntry entry = authMap.get(host);
        if (entry == null) return null;
        if (now - entry.seenAtMs > AUTH_TTL_MS) {
            authMap.remove(host, entry);
            return null;
        }
        if (request.header("Authorization") != null) return null;
        for (String name : url.queryParameterNames()) {
            if (SIGNED_PARAMS.contains(name.toLowerCase(Locale.ROOT))) return null;
        }
        builder.url(url.newBuilder().addQueryParameter("auth", entry.auth).build());
        return entry;
    }

    private record AuthEntry(String auth, long seenAtMs) {
    }
}
