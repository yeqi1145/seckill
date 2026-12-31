package com.liu.seckill.service;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TokenServiceTest {

    private final TokenService tokenService = new TokenService("test-secret", 120);

    @Test
    void issueThenVerify() {
        String token = tokenService.issue(1001L);
        assertEquals(1001L, tokenService.verify(token));
    }

    @Test
    void tamperedTokenRejected() {
        String token = tokenService.issue(1001L);
        String tampered = token.substring(0, token.length() - 1) + (token.endsWith("a") ? "b" : "a");
        assertNull(tokenService.verify(tampered));
        // 自己拼一个 userId=9999 的 payload，没有密钥签不出合法签名
        String forged = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("9999." + (System.currentTimeMillis() + 60_000)).getBytes());
        assertNull(tokenService.verify(forged + ".deadbeef"));
    }

    @Test
    void tokenSignedWithOtherSecretRejected() {
        TokenService other = new TokenService("another-secret", 120);
        assertNull(tokenService.verify(other.issue(1001L)));
    }

    @Test
    void expiredTokenRejected() {
        TokenService expired = new TokenService("test-secret", -1);
        assertNull(tokenService.verify(expired.issue(1001L)));
    }

    @Test
    void garbageRejected() {
        assertNull(tokenService.verify(null));
        assertNull(tokenService.verify(""));
        assertNull(tokenService.verify("abc"));
        assertNull(tokenService.verify("a.b"));
        assertNull(tokenService.verify("notbase64.zzz"));
    }
}
