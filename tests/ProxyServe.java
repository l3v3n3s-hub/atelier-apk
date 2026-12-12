package com.atelier.app;

import java.util.concurrent.CountDownLatch;

/**
 * Lance le vrai ProxyServer hors Android et publie son URL sur stdout.
 * Utilise par tests/e2e-inference.test.js pour parler a un vrai llama-server
 * en passant par le meme proxy que la WebView.
 */
public final class ProxyServe {

    public static void main(String[] args) throws Exception {
        final ProxyServer proxy = new ProxyServer(0, "e2etoken", 30000, null);
        proxy.start();
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                proxy.close();
            }
        }));
        System.out.println("PROXY=" + proxy.baseUrl());
        System.out.flush();
        new CountDownLatch(1).await();
    }
}
