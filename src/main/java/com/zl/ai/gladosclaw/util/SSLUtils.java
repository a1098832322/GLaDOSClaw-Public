package com.zl.ai.gladosclaw.util;

import javax.net.ssl.*;

/**
 * SSL 工具类
 *
 * <p>只提供"使用系统默认信任库"的安全实现。历史上本类曾暴露
 * {@code getTrustAllManager()} / {@code getTrustAllSSLSocketFactory()} /
 * {@code getTrustAllHostnameVerifier()} 三个跳过证书校验的公开 API
 * （QUAL-P2-17）。即使生产路径未使用，这类公开危险 API 也极易被误用，
 * 因此已整体删除；如确需在测试中校验自签名证书，请在测试代码内自行构建
 * 专用的 {@code SSLContext}，不要再把它放回生产源码。</p>
 */
public class SSLUtils {

    /**
     * 获取使用系统默认证书链的 SSLSocketFactory。
     * 
     * 推荐在访问正规 CA 签发证书的 API（如钉钉、飞书官方 API）时使用，
     * 避免信任所有证书带来的中间人攻击风险。
     * 
     * @return 系统默认的 SSLSocketFactory
     */
    public static SSLSocketFactory getDefaultSSLSocketFactory() {
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, null, null);
            return sslContext.getSocketFactory();
        } catch (Exception e) {
            throw new RuntimeException("Failed to create default SSLSocketFactory", e);
        }
    }
    
    /**
     * 获取系统默认的 X509TrustManager。
     * 
     * 使用系统内置的 CA 证书库进行证书验证。
     * 
     * @return 系统默认的 X509TrustManager
     */
    public static X509TrustManager getDefaultTrustManager() {
        try {
            javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory
                    .getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((java.security.KeyStore) null);
            for (javax.net.ssl.TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) {
                    return (X509TrustManager) tm;
                }
            }
            throw new RuntimeException("No X509TrustManager found in default TrustManagerFactory");
        } catch (Exception e) {
            throw new RuntimeException("Failed to get default X509TrustManager", e);
        }
    }
}
