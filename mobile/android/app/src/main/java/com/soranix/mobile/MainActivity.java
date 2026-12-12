package com.soranix.mobile;

import android.os.Bundle;
import android.webkit.PermissionRequest;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;
import com.getcapacitor.BridgeWebViewClient;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(SoranixNative.class);
        super.onCreate(savedInstanceState);
        // Spotify's sign-in sends you back to https://127.0.0.1/?code=...: that's this app's own
        // page, but the redirect after Spotify's form goes out to the network (nothing is there,
        // "connection refused"); loaded again from here, the app serves it and the sign-in ends
        bridge.setWebViewClient(new BridgeWebViewClient(bridge) {
            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                String u = request.getUrl().toString();
                if (request.isForMainFrame() && u.startsWith("https://127.0.0.1/")) { view.post(() -> view.loadUrl(u)); return; }
                super.onReceivedError(view, request, error);
            }
        });
        // Spotify's player plays protected (DRM) audio: the web view asks the app first
        bridge.getWebView().setWebChromeClient(new BridgeWebChromeClient(bridge) {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                for (String r : request.getResources()) {
                    if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID});
                        return;
                    }
                }
                super.onPermissionRequest(request);
            }
        });
    }
}
