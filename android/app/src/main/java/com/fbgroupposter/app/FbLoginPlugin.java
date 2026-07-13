package com.fbgroupposter.app;

import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

@CapacitorPlugin(name = "FbLogin")
public class FbLoginPlugin extends Plugin {
    private static final String TAG = "FbLogin";
    private Dialog dialog;
    private WebView fbWebView;
    private Handler pollHandler;
    private Runnable pollRunnable;
    private boolean resolved = false;

    @PluginMethod
    public void startLogin(final PluginCall call) {
        resolved = false;
        getActivity().runOnUiThread(new Runnable() {
            @Override
            public void run() {
                dialog = new Dialog(getActivity(), android.R.style.Theme_Light_NoTitleBar_Fullscreen);
                fbWebView = new WebView(getActivity());

                WebSettings settings = fbWebView.getSettings();
                settings.setJavaScriptEnabled(true);
                settings.setDomStorageEnabled(true);

                CookieManager.getInstance().setAcceptThirdPartyCookies(fbWebView, true);

                // Mobile UA so the user sees the normal mobile Facebook login
                settings.setUserAgentString("Mozilla/5.0 (Linux; Android 10; SM-G975F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");

                settings.setUseWideViewPort(true);
                settings.setLoadWithOverviewMode(true);
                settings.setSupportZoom(true);
                settings.setBuiltInZoomControls(true);
                settings.setDisplayZoomControls(false);

                fbWebView.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        super.onPageFinished(view, url);
                        Log.d(TAG, "onPageFinished: " + url);
                        checkLoginStatus(call);
                    }

                    @Override
                    public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                        super.doUpdateVisitedHistory(view, url, isReload);
                        Log.d(TAG, "doUpdateVisitedHistory: " + url);
                        checkLoginStatus(call);
                    }
                });

                dialog.setContentView(fbWebView);
                dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(DialogInterface dialogInterface) {
                        stopPolling();
                        if (!resolved) {
                            call.reject("cancelled");
                        }
                    }
                });

                dialog.show();
                fbWebView.loadUrl("https://m.facebook.com/");

                // Robust fallback: poll cookies every second in case page callbacks miss the login moment
                pollHandler = new Handler(Looper.getMainLooper());
                pollRunnable = new Runnable() {
                    @Override
                    public void run() {
                        if (resolved) return;
                        checkLoginStatus(call);
                        if (!resolved) {
                            pollHandler.postDelayed(this, 1000);
                        }
                    }
                };
                pollHandler.postDelayed(pollRunnable, 1500);
            }
        });
    }

    private void checkLoginStatus(PluginCall call) {
        if (resolved) return;
        String cookies = CookieManager.getInstance().getCookie("https://www.facebook.com");
        if (cookies == null) {
            cookies = CookieManager.getInstance().getCookie("https://facebook.com");
        }
        Log.d(TAG, "checkLoginStatus present=" + (cookies != null) + " hasCUser=" + (cookies != null && cookies.contains("c_user=")));

        if (cookies != null && cookies.contains("c_user=")) {
            resolved = true;
            stopPolling();
            if (dialog != null && dialog.isShowing()) {
                dialog.dismiss();
            }
            JSObject ret = new JSObject();
            ret.put("success", true);
            ret.put("cookies", cookies);
            Log.d(TAG, "LOGIN CONFIRMED - resolving to dashboard");
            call.resolve(ret);
        }
    }

    private void stopPolling() {
        if (pollHandler != null && pollRunnable != null) {
            pollHandler.removeCallbacks(pollRunnable);
        }
    }

    @PluginMethod
    public void logout(final PluginCall call) {
        getActivity().runOnUiThread(new Runnable() {
            @Override
            public void run() {
                // Clear the entire Facebook session
                CookieManager.getInstance().removeAllCookies(null);
                CookieManager.getInstance().flush();
                WebStorage.getInstance().deleteAllData();
                Log.d(TAG, "Logged out - all cookies and storage cleared");
                JSObject ret = new JSObject();
                ret.put("success", true);
                call.resolve(ret);
            }
        });
    }

    // ==================== GROUP SCRAPING ====================
    private WebView scraper;
    private Dialog scrapeDialog;
    private List<JSONObject> collected;
    private HashSet<String> seenGroups;
    private java.util.HashMap<String, JSONObject> byId;
    private int pageCount;
    private int announcedTotal;
    private String lastProcessedUrl;
    private boolean fellBack;
    private boolean desktopStarted;
    private static final int MAX_PAGES = 20;

    // Click the 'See all' / 'All groups you've joined' trigger so the full list is shown
    private static final String CLICK_TRIGGER_JS =
            "(function(){" +
            "var best=null;var score=-1;var cand=document.querySelectorAll('a,div[role=button],span,button');" +
            "for(var i=0;i<cand.length;i++){var el=cand[i];var tx=(el.innerText||el.textContent||'').trim();" +
            "if(!tx)continue;" +
            "var isJoined=/All groups you've joined/i.test(tx);var isSeeAll=/^See all$/i.test(tx);" +
            "if(!isJoined&&!isSeeAll)continue;" +
            "var s=0;if(isJoined)s+=100;if(isSeeAll)s+=20;" +
            "var ga=el.querySelectorAll?el.querySelectorAll('a[href*=\"/groups/\"]'):[];s-=ga.length*5;" +
            "var rect=el.getBoundingClientRect();if(rect.width>0&&rect.height>0)s+=30;" +
            "if(s>score){score=s;best=el;}}" +
            "if(best){best.click();return 'clicked:'+((best.innerText||best.textContent||'').trim());}" +
            "return 'none';})();";

    // Aggressively scroll EVERY scrollable container that holds group links, plus the window
    // and document, and pull the last card into view to force a virtualized list to load more.
    private static final String SCROLL_JS =
            "(function(){var moved=false;var links=document.querySelectorAll('a[href*=\"/groups/\"]');" +
            "var seen=[];for(var i=0;i<links.length;i++){var e=links[i];while(e){try{var oy=getComputedStyle(e).overflowY;" +
            "if((oy==='auto'||oy==='scroll')&&e.scrollHeight>e.clientHeight+5){if(seen.indexOf(e)<0){seen.push(e);var b=e.scrollTop;e.scrollTop=e.scrollHeight;if(e.scrollTop>b+2)moved=true;}break;}}catch(err){}e=e.parentElement;}}" +
            "var wb=window.scrollY;window.scrollTo(0,document.documentElement.scrollHeight);if(window.scrollY>wb+2)moved=true;" +
            "try{var de=document.scrollingElement||document.documentElement;var db=de.scrollTop;de.scrollTop=de.scrollHeight;if(de.scrollTop>db+2)moved=true;}catch(e){}" +
            "if(links.length){try{links[links.length-1].scrollIntoView(false);}catch(e){}}" +
            "try{window.dispatchEvent(new Event('scroll'));}catch(e){}" +
            "return moved?'1':'0';})();";

    // Read the number Facebook shows in \"All groups you've joined (N)\" so we know when we're done
    private static final String TOTAL_JS =
            "(function(){var c=document.querySelectorAll('a,div,span,h1,h2,h3');" +
            "for(var i=0;i<c.length;i++){var t=(c[i].innerText||c[i].textContent||'');" +
            "var m=t.match(/joined\\s*\\((\\d+)\\)/i);if(m)return m[1];}return '';})();";

    // Diagnostic: count how many UNIQUE group ids are currently rendered in the DOM
    private static final String DUMP_JS =
            "(function(){var links=document.querySelectorAll('a[href*=\"/groups/\"]');var ids={};" +
            "for(var i=0;i<links.length;i++){var m=(links[i].getAttribute('href')||'').match(/\\/groups\\/(\\d+)/);if(m)ids[m[1]]=1;}" +
            "var k=Object.keys(ids);return JSON.stringify({vh:window.innerHeight,sh:document.documentElement.scrollHeight,uniq:k.length,ids:k});})();";

    // Scrape the plain mobile (mbasic) group list: each group is a simple <a href=/groups/ID>Name</a>
    private static final String MBASIC_SCRAPE_JS =
            "(function(){var out=[];var links=document.querySelectorAll('a[href*=\"/groups/\"]');" +
            "var bad=/^(see more|see all|join|joined|discover|create|groups|members?|your groups|see more groups)$/i;" +
            "for(var i=0;i<links.length;i++){var a=links[i];var hh=a.getAttribute('href')||'';var m=hh.match(/\\/groups\\/(\\d+)/);if(!m)continue;var id=m[1];" +
            "var t=(a.textContent||'').replace(/\\s+/g,' ').trim();if(!t||bad.test(t))continue;if(t.length>80)t=t.substring(0,80);" +
            "var img='';var p=a;for(var d=0;d<4&&p;d++){var im=p.querySelector?p.querySelector('img'):null;if(im){var s=im.getAttribute('src')||'';if(s&&s.indexOf('data:')!==0){img=s;break;}}p=p.parentElement;}" +
            "out.push({id:id,name:t,image:img});}return JSON.stringify(out);})();";

    // Find the mbasic 'See more groups' pagination link so we can read the next page
    private static final String NEXT_LINK_JS =
            "(function(){var as=document.querySelectorAll('a');for(var i=0;i<as.length;i++){" +
            "var t=(as[i].textContent||'').replace(/\\s+/g,' ').trim();" +
            "if(/^see more( groups)?$/i.test(t)){return as[i].getAttribute('href')||'';}}return '';})();";

    // Scrape all currently-visible group cards: id, cleaned name, and image (img/svg/background)
    private static final String SCRAPE_JS =
            "(function(){function findImg(el){if(!el)return '';var im=el.querySelector?el.querySelector('img'):null;if(im){var s=im.getAttribute('src')||im.getAttribute('data-src')||'';if(s&&s.indexOf('data:')!==0)return s;}" +
            "var si=el.querySelector?el.querySelector('image'):null;if(si){var s2=si.getAttribute('xlink:href')||si.getAttribute('href')||'';if(s2&&s2.indexOf('data:')!==0)return s2;}" +
            "var ds=el.querySelectorAll?el.querySelectorAll('*'):[];for(var i=0;i<ds.length;i++){try{var bg=getComputedStyle(ds[i]).backgroundImage;if(bg&&bg.indexOf('url(')===0){var u=bg.slice(4,-1).replace(/[\"']/g,'');if(u&&u.indexOf('data:')!==0)return u;}}catch(e){}}return '';}" +
            "var map={};var links=document.querySelectorAll('a[href*=\"/groups/\"]');" +
            "var bad=/^(see all|see more|join|joined|discover|create|invite|share|write|comment|like|view|your groups|groups|members?)$/i;" +
            "for(var i=0;i<links.length;i++){var a=links[i];var h=a.getAttribute('href')||'';var m=h.match(/\\/groups\\/(\\d+)/);if(!m)continue;var id=m[1];" +
            "var t=(a.textContent||'').replace(/\\s+/g,' ').trim();t=t.replace(/\\s*Last active.*$/i,'').replace(/\\s*·.*$/,'').trim();if(t.length>80)t=t.substring(0,80);" +
            "if(!map[id])map[id]={id:id,name:'',image:''};" +
            "if(t&&t.length>=2&&!bad.test(t)&&map[id].name==='')map[id].name=t;" +
            "if(map[id].image===''){var im2=findImg(a)||findImg(a.parentElement)||(a.parentElement?findImg(a.parentElement.parentElement):'');if(im2)map[id].image=im2;}}" +
            "var out=[];for(var k in map){out.push(map[k]);}return JSON.stringify(out);})();";

    @PluginMethod
    public void fetchGroups(final PluginCall call) {
        getActivity().runOnUiThread(new Runnable() {
            @Override
            public void run() {
                collected = new ArrayList<>();
                seenGroups = new HashSet<>();
                byId = new java.util.HashMap<>();
                pageCount = 0;
                announcedTotal = -1;
                lastProcessedUrl = null;
                fellBack = false;
                desktopStarted = false;

                scraper = new WebView(getActivity());
                WebSettings s = scraper.getSettings();
                s.setJavaScriptEnabled(true);
                s.setDomStorageEnabled(true);
                // Mobile UA so mbasic serves the plain, paginated list of joined groups
                s.setUserAgentString("Mozilla/5.0 (Linux; Android 10; SM-G975F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
                CookieManager.getInstance().setAcceptThirdPartyCookies(scraper, true);

                // Host the WebView in a full-screen dialog covered by a black spinner overlay,
                // so the user only sees "Syncing..." while we page through the list.
                FrameLayout root = new FrameLayout(getActivity());
                root.addView(scraper, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                LinearLayout overlay = new LinearLayout(getActivity());
                overlay.setBackgroundColor(Color.parseColor("#000000"));
                overlay.setOrientation(LinearLayout.VERTICAL);
                overlay.setGravity(Gravity.CENTER);
                ProgressBar pb = new ProgressBar(getActivity());
                TextView tv = new TextView(getActivity());
                tv.setText("Syncing your Facebook groups...");
                tv.setTextColor(Color.WHITE);
                tv.setPadding(0, 40, 0, 0);
                tv.setGravity(Gravity.CENTER);
                overlay.addView(pb);
                overlay.addView(tv);
                root.addView(overlay, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                scrapeDialog = new Dialog(getActivity(), android.R.style.Theme_Black_NoTitleBar_Fullscreen);
                scrapeDialog.setContentView(root);
                scrapeDialog.setCancelable(false);
                scrapeDialog.show();

                final Handler h = new Handler(Looper.getMainLooper());

                scraper.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        super.onPageFinished(view, url);
                        if (url == null || url.equals(lastProcessedUrl)) return;
                        Log.d(TAG, "page loaded: " + url);
                        final WebView v = view;
                        if (url.contains("mbasic.facebook.com")) {
                            // Mobile plain site: scrape this page, then follow "See more".
                            lastProcessedUrl = url;
                            h.postDelayed(new Runnable() {
                                @Override
                                public void run() { processMbasicPage(v, call); }
                            }, 700);
                        } else if (fellBack) {
                            // Desktop fallback page loaded: run the scroll+scrape driver once.
                            if (!desktopStarted) {
                                desktopStarted = true;
                                h.postDelayed(new Runnable() {
                                    @Override
                                    public void run() { scrollAndScrape(v, call); }
                                }, 1500);
                            }
                        } else {
                            // mbasic redirected away (unavailable) -> fall back to desktop.
                            fallbackToDesktop(v, call);
                        }
                    }
                });

                // Plain mobile list of joined groups, paginated with "See more groups" links
                scraper.loadUrl("https://mbasic.facebook.com/groups/?seemore");
            }
        });
    }

    // Read one mbasic page of groups, then follow the "See more groups" link to the next page.
    // This walks the whole list one page after another - no scrolling, no guessing.
    private void processMbasicPage(final WebView view, final PluginCall call) {
        view.evaluateJavascript(MBASIC_SCRAPE_JS, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                mergeVisible(value);
                final int total = collected.size();
                view.evaluateJavascript(NEXT_LINK_JS, new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String next) {
                        String href = "";
                        try {
                            Object o = new JSONTokener(next).nextValue();
                            if (o instanceof String) href = (String) o;
                        } catch (Exception ignored) {}
                        boolean hasNext = href != null && !href.isEmpty();
                        Log.d(TAG, "mbasic page=" + pageCount + " total=" + total + " hasNext=" + hasNext);
                        if (!hasNext || pageCount >= MAX_PAGES) {
                            if (total == 0 && !fellBack) {
                                fallbackToDesktop(view, call);
                            } else {
                                finishScrape(call);
                            }
                            return;
                        }
                        pageCount++;
                        String abs = href.startsWith("http")
                                ? href
                                : ("https://mbasic.facebook.com" + (href.startsWith("/") ? "" : "/") + href);
                        view.loadUrl(abs);
                    }
                });
            }
        });
    }

    // If mbasic is unavailable (redirects to www/login), fall back to the desktop scroll scrape.
    private void fallbackToDesktop(final WebView view, final PluginCall call) {
        if (fellBack) return;
        fellBack = true;
        lastProcessedUrl = null;
        Log.d(TAG, "mbasic unavailable - falling back to desktop scroll scrape");
        view.getSettings().setUserAgentString("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        view.loadUrl("https://www.facebook.com/groups/joins/?nav_source=tab&ordering=viewer_added");
    }

    // Drive the full list: click the expand trigger, read the announced total, then keep
    // scrolling + scraping until we've read every joined group (one after the other),
    // instead of stopping early and guessing.
    private void scrollAndScrape(final WebView view, final PluginCall call) {
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            int cycle = 0;
            int lastTotal = -1;
            int stable = 0;
            @Override
            public void run() {
                final Runnable self = this;
                cycle++;
                final int thisCycle = cycle;
                if (thisCycle == 1) {
                    view.evaluateJavascript(DUMP_JS, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String v) {
                            Log.d(TAG, "DUMP " + v);
                        }
                    });
                }
                // 1) Read how many groups Facebook says we've joined
                view.evaluateJavascript(TOTAL_JS, new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String tv) {
                        try {
                            String d = (String) new JSONTokener(tv).nextValue();
                            if (d != null && d.length() > 0) announcedTotal = Integer.parseInt(d.trim());
                        } catch (Exception ignored) {}

                        // 2) In the first few cycles, click "All groups you've joined" / "See all"
                        // to expand the preview carousel into the full list.
                        boolean needExpand = thisCycle <= 4;
                        final Runnable afterClick = new Runnable() {
                            @Override
                            public void run() {
                                // 3) Scroll the list, then scrape whatever is now visible.
                                view.evaluateJavascript(SCROLL_JS, new ValueCallback<String>() {
                                    @Override
                                    public void onReceiveValue(String mv) {
                                        h.postDelayed(new Runnable() {
                                            @Override
                                            public void run() {
                                                view.evaluateJavascript(SCRAPE_JS, new ValueCallback<String>() {
                                                    @Override
                                                    public void onReceiveValue(String value) {
                                                        mergeVisible(value);
                                                        int total = collected.size();
                                                        Log.d(TAG, "cycle " + thisCycle + " total=" + total + " announced=" + announcedTotal);
                                                        if (total == lastTotal) { stable++; } else { stable = 0; lastTotal = total; }
                                                        boolean haveAll = announcedTotal > 0 && total >= announcedTotal;
                                                        boolean stalled = stable >= 8 && thisCycle >= 10;
                                                        boolean done = haveAll || thisCycle >= 80 || stalled;
                                                        if (done) {
                                                            finishScrape(call);
                                                        } else {
                                                            h.postDelayed(self, 600);
                                                        }
                                                    }
                                                });
                                            }
                                        }, 700);
                                    }
                                });
                            }
                        };
                        if (needExpand) {
                            view.evaluateJavascript(CLICK_TRIGGER_JS, new ValueCallback<String>() {
                                @Override
                                public void onReceiveValue(String v) {
                                    Log.d(TAG, "trigger click: " + v);
                                    h.postDelayed(afterClick, 900);
                                }
                            });
                        } else {
                            afterClick.run();
                        }
                    }
                });
            }
        }, 400);
    }

    // Merge the currently-visible group cards into the accumulated set (handles virtualized lists)
    private void mergeVisible(String value) {
        try {
            String decoded = (String) new JSONTokener(value).nextValue();
            JSONArray arr = new JSONArray(decoded);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject g = arr.getJSONObject(i);
                String id = g.optString("id", "");
                if (id.isEmpty()) continue;
                String name = g.optString("name", "");
                String image = g.optString("image", "");
                JSONObject existing = byId.get(id);
                if (existing == null) {
                    if (name.isEmpty()) continue; // need a real name to count it as a group
                    JSONObject ng = new JSONObject();
                    ng.put("id", id);
                    ng.put("name", name);
                    ng.put("image", image);
                    byId.put(id, ng);
                    seenGroups.add(id);
                    collected.add(ng);
                } else {
                    if (existing.optString("image", "").isEmpty() && !image.isEmpty()) existing.put("image", image);
                    if (existing.optString("name", "").isEmpty() && !name.isEmpty()) existing.put("name", name);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "mergeVisible error", e);
        }
    }

    private void finishScrape(PluginCall call) {
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject g : collected) arr.put(g);
            JSObject ret = new JSObject();
            ret.put("groups", new JSArray(arr.toString()));
            int withImage = 0;
            for (JSONObject g : collected) if (!g.optString("image", "").isEmpty()) withImage++;
            Log.d(TAG, "fetchGroups DONE, total=" + collected.size() + " withImage=" + withImage);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("scrape_failed: " + e.getMessage());
        } finally {
            if (scrapeDialog != null && scrapeDialog.isShowing()) {
                scrapeDialog.dismiss();
            }
            scrapeDialog = null;
            if (scraper != null) {
                scraper.destroy();
                scraper = null;
            }
        }
    }

    @PluginMethod
    public void isLoggedIn(final PluginCall call) {
        String cookies = CookieManager.getInstance().getCookie("https://www.facebook.com");
        if (cookies == null) {
            cookies = CookieManager.getInstance().getCookie("https://facebook.com");
        }
        boolean loggedIn = cookies != null && cookies.contains("c_user=");
        JSObject ret = new JSObject();
        ret.put("loggedIn", loggedIn);
        call.resolve(ret);
    }
}
