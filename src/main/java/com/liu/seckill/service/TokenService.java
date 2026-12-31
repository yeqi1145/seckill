package com.liu.seckill.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 极简 token：base64url(userId.过期时间戳) + HMAC-SHA256 签名。
 * 服务端不存状态，验签 + 看过期时间就知道是不是我们发的、有没有被改过。
 */
@Service
public class TokenService {

    private static final String HMAC = "HmacSHA256";

    private final byte[] secret;
    private final long ttlMinutes;

    public TokenService(@Value("${seckill.auth.secret:seckill-demo-secret-change-me}") String secret,
                        @Value("${seckill.auth.token-ttl-minutes:120}") long ttlMinutes) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.ttlMinutes = ttlMinutes;
    }

    public String issue(Long userId) {
        long expireAt = System.currentTimeMillis() + ttlMinutes * 60_000L;
        String payload = userId + "." + expireAt;
        String body = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return body + "." + sign(body);
    }

    /** 校验通过返回 userId；不合法、被改过、过期一律返回 null */
    public Long verify(String token) {
        if (token == null) {
            return null;
        }
        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1) {
            return null;
        }
        String body = token.substring(0, dot);
        String sig = token.substring(dot + 1);
        if (!MessageDigest.isEqual(sign(body).getBytes(StandardCharsets.UTF_8),
                sig.getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8);
            String[] parts = payload.split("\\.");
            if (parts.length != 2) {
                return null;
            }
            long expireAt = Long.parseLong(parts[1]);
            if (expireAt < System.currentTimeMillis()) {
                return null;
            }
            return Long.parseLong(parts[0]);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String sign(String body) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret, HMAC));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("token 签名失败", e);
        }
    }
}
