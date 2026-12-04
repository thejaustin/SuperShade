package com.supershade.shizuku;

import android.content.Context;
import androidx.annotation.Keep;
import java.io.BufferedReader;
import java.io.InputStreamReader;

@Keep
public class ShadeCommanderService extends IShadeCommander.Stub {

    /** Runs as the shell user, so MediaRouter2 here has MEDIA_CONTENT_CONTROL. */
    private Context context;

    @Keep
    public ShadeCommanderService() {
    }

    @Keep
    public ShadeCommanderService(Context context) {
        // MediaRouter2's proxy mode calls getApplicationContext(), which is null for the
        // context a Shizuku user service gets.
        this.context = new android.content.ContextWrapper(context) {
            @Override
            public Context getApplicationContext() {
                return this;
            }
        };
    }

    // --- Media output (the system shade's output switcher, done with MediaRouter2) ---

    private Object routerFor(String pkg) throws Exception {
        if (context == null) return null;
        return Class.forName("android.media.MediaRouter2")
            .getMethod("getInstance", Context.class, String.class)
            .invoke(null, context, pkg);
    }

    private static Object systemController(Object router) throws Exception {
        return router.getClass().getMethod("getSystemController").invoke(router);
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<Object> routes(Object controller, String getter) throws Exception {
        return (java.util.List<Object>) controller.getClass().getMethod(getter).invoke(controller);
    }

    @Override
    public String listAudioOutputs(String pkg) {
        try {
            Object router = routerFor(pkg);
            if (router == null) return "[]";
            Object controller = systemController(router);
            org.json.JSONArray out = new org.json.JSONArray();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String getter : new String[] {"getSelectedRoutes", "getTransferableRoutes"}) {
                boolean selected = getter.equals("getSelectedRoutes");
                for (Object route : routes(controller, getter)) {
                    android.media.MediaRoute2Info info = (android.media.MediaRoute2Info) route;
                    if (!seen.add(info.getId())) continue;
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", info.getId());
                    o.put("name", String.valueOf(info.getName()));
                    o.put("type", info.getType());
                    o.put("selected", selected);
                    out.put(o);
                }
            }
            return out.toString();
        } catch (Throwable t) {
            android.util.Log.w("ShadeCommander", "listAudioOutputs failed", t);
            return "[]";
        }
    }

    @Override
    public boolean selectAudioOutput(String pkg, String routeId) {
        try {
            Object router = routerFor(pkg);
            if (router == null) return false;
            for (Object route : routes(systemController(router), "getTransferableRoutes")) {
                android.media.MediaRoute2Info info = (android.media.MediaRoute2Info) route;
                if (info.getId().equals(routeId)) {
                    router.getClass().getMethod("transferTo", android.media.MediaRoute2Info.class).invoke(router, info);
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            android.util.Log.w("ShadeCommander", "selectAudioOutput failed", t);
            return false;
        }
    }

    @Override
    public boolean exec(String[] cmd) {
        try {
            Process process = new ProcessBuilder(cmd).start();
            try {
                return process.waitFor() == 0;
            } finally {
                process.getInputStream().close();
                process.getErrorStream().close();
                process.getOutputStream().close();
                process.destroy();
            }
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String execForOutput(String[] cmd) {
        try {
            Process process = new ProcessBuilder(cmd).start();
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(line);
                }
                return sb.toString().trim();
            } finally {
                process.getInputStream().close();
                process.getErrorStream().close();
                process.getOutputStream().close();
                process.destroy();
            }
        } catch (Exception e) {
            return "";
        }
    }

    public void destroy() {
        System.exit(0);
    }
}
