package app.openfork.mobile;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.UUID;

/** Small settings store: server address, credentials and the design width of the chat UI. */
final class Prefs {
    private final SharedPreferences sp;

    Prefs(Context c) {
        sp = c.getApplicationContext().getSharedPreferences("openfork", Context.MODE_PRIVATE);
    }

    String serverUrl() {
        String u = sp.getString("serverUrl", "http://127.0.0.1:4097").trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    String username() {
        return sp.getString("username", "opencode");
    }

    String password() {
        return sp.getString("password", "");
    }

    int designWidth() {
        return sp.getInt("designWidth", 900);
    }

    void setDesignWidth(int w) {
        sp.edit().putInt("designWidth", w).apply();
    }

    void saveServer(String url, String user, String pass) {
        sp.edit().putString("serverUrl", url.trim()).putString("username", user.trim()).putString("password", pass).apply();
    }

    /** Stable id of this phone as a browser host. */
    String hostId() {
        String id = sp.getString("hostId", null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            sp.edit().putString("hostId", id).apply();
        }
        return id;
    }
}
