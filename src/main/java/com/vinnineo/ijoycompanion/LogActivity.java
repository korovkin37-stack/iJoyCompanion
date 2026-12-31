package com.vinnineo.ijoycompanion;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** v0.4: экран логов компаньона — лента событий (BT, уведомления, музыка, обложки). */
public class LogActivity extends Activity {
    private TextView text;
    private ScrollView scroll;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() { render(); ui.postDelayed(this, 1000); }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_log);
        text = findViewById(R.id.log_text);
        scroll = findViewById(R.id.log_scroll);
        Button clear = findViewById(R.id.b_clear);
        clear.setOnClickListener(v -> { CompanionService.clearLog(); render(); });
    }

    @Override protected void onResume() { super.onResume(); ui.post(tick); }
    @Override protected void onPause() { super.onPause(); ui.removeCallbacks(tick); }

    private void render() {
        List<String> lines = CompanionService.logSnapshot();
        if (lines.isEmpty()) { text.setText("событий пока нет"); return; }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        text.setText(sb.toString());
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
    }
}
