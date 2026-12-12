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
            // Android can stop the page's process to free memory (on small devices, while the
            // hidden pages play). Left alone, the whole app goes down with it, and a few of those
            // in a row get the app blocked from starting (a white screen until the device
            // restarts). Instead the player page starts again (the music too, from Soranix's
            // saved state), and the hidden pages are rebuilt when they're next asked for.
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                android.util.Log.w("Soranix", "page process gone (crashed: " + detail.didCrash() + "): starting again");
                SoranixNative.resetHidden();
                recreate();
                return true;
            }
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
