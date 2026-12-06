package dev.ps1stream.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Start screen with two themed sections — PS1 (discs streamed from the server) and SEGA (Genesis /
 * Mega Drive cartridges) — each a grid of game cards, plus a settings section. A card shows the
 * game's thumbnail (saved from the last frame when the game is closed) and launches EmuActivity.
 */
public class MainActivity extends Activity {
    static final String PREFS = "settings";
    /** Server used until one is set in Settings. */
    static final String DEFAULT_URL = "http://lmcode2.ir/ps/";
    private static final String DEFAULT_IDS = "driver-openbios,road";
    private static final int PS1 = 0, SEGA = 1, SETTINGS = 2;
    private static final int COLS = 4;

    private SharedPreferences prefs;
    private final List<String> ids = new ArrayList<>();
    private int section = PS1;

    private FrameLayout root;
    private Backdrop backdrop;
    private TextView headTitle, headSub;
    private final TextView[] tabs = new TextView[3];
    private ScrollView body;
    private EditText url, cache;
    private View settingsView;

    // ---- theme ----

    private static final class Theme {
        final int bgTop, bgBottom, accent, card, text, muted;
        final String title, sub;
        final int[] placeholders;
        Theme(int bgTop, int bgBottom, int accent, int card, int text, int muted, String title, String sub, int... placeholders) {
            this.bgTop = bgTop; this.bgBottom = bgBottom; this.accent = accent; this.card = card;
            this.text = text; this.muted = muted; this.title = title; this.sub = sub; this.placeholders = placeholders;
        }
    }

    private static final Theme[] THEMES = {
        new Theme(Color.rgb(30, 32, 40), Color.rgb(12, 13, 18), Color.rgb(90, 140, 255), Color.rgb(44, 47, 58),
            Color.WHITE, Color.rgb(165, 170, 185), "PS1", "پلی‌استیشن ۱  •  بازی‌های دیسکی از سرور",
            Color.rgb(226, 72, 84), Color.rgb(60, 180, 130), Color.rgb(80, 135, 245), Color.rgb(225, 120, 200)),
        new Theme(Color.rgb(8, 28, 92), Color.rgb(2, 6, 26), Color.rgb(235, 40, 50), Color.rgb(14, 34, 90),
            Color.WHITE, Color.rgb(150, 175, 230), "SEGA", "GENESIS  •  MEGA DRIVE   —   بازی‌های سگا",
            Color.rgb(30, 110, 230), Color.rgb(235, 40, 50), Color.rgb(20, 160, 200), Color.rgb(250, 180, 30)),
        new Theme(Color.rgb(26, 30, 40), Color.rgb(10, 12, 18), Color.rgb(120, 200, 160), Color.rgb(36, 42, 54),
            Color.WHITE, Color.rgb(165, 170, 185), "تنظیمات", "Settings"),
    };

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.contains("url")) prefs.edit().putString("url", DEFAULT_URL).apply();
        for (String id : prefs.getString("ids", DEFAULT_IDS).split(",")) {
            if (!id.trim().isEmpty() && !ids.contains(id.trim())) ids.add(id.trim());
        }
        if (prefs.getInt("cartsAdded", 0) < 1) {        // once: add the free Sega homebrew games to the list
            for (CartGames.Cart c : CartGames.ALL) if (!ids.contains(c.id)) ids.add(c.id);
            prefs.edit().putInt("cartsAdded", 1).apply();
        }
        addNewRoms();
        Intent intent = getIntent();
        // adb: am start -n dev.ps1stream.tv/.MainActivity --es url http://host/PS1/ --es id driver --ez autostart true
        String extraUrl = intent.getStringExtra("url"), extraId = intent.getStringExtra("id");
        if (extraUrl != null) prefs.edit().putString("url", extraUrl).apply();
        // adb / tests: --ez swan true (PS1 on SwanStation, GPU HD) --ei hdScale 3
        if (intent.hasExtra("swan")) prefs.edit().putBoolean("swan", intent.getBooleanExtra("swan", false)).apply();
        if (intent.hasExtra("hdScale")) prefs.edit().putInt("hdScale", intent.getIntExtra("hdScale", 0)).apply();
        if (extraId != null && !ids.contains(extraId)) ids.add(0, extraId);
        saveIds();

        buildUi();
        section = prefs.getInt("section", PS1);
        if (extraId != null) section = CartGames.isCart(extraId) ? SEGA : PS1;
        showSection(section, true);

        if (intent.getBooleanExtra("autostart", false) && extraId != null && state == null) {
            launch(extraId);
            // Started by another app (Milo Motion "Milo Driver"): leave only the game on its back stack,
            // so exiting the game returns to that app instead of this screen.
            if (intent.getBooleanExtra("finishAfterLaunch", false)) finish();
        }
    }

    /** ROM files pushed into files/roms since last time join the SEGA list (once: a removed one stays removed). */
    private void addNewRoms() {
        java.util.Set<String> seen = new java.util.HashSet<>(prefs.getStringSet("seenRoms", new java.util.HashSet<String>()));
        boolean changed = false;
        for (String id : CartGames.scan(romDir())) {
            if (seen.add(id) && !ids.contains(id)) ids.add(id);
            changed = true;
        }
        if (changed) { prefs.edit().putStringSet("seenRoms", seen).apply(); saveIds(); }
    }

    private File romDir() {
        File base = getExternalFilesDir(null);
        return new File(base != null ? base : getFilesDir(), "roms");
    }

    private boolean resumedOnce, inGame;

    @Override
    protected void onResume() {
        super.onResume();
        // Opened from Milo Motion's "Retro Games" tile: leaving a game goes straight back to Milo's menu.
        if (inGame && getIntent().getBooleanExtra("fromMilo", false)) { finish(); return; }
        inGame = false;
        if (resumedOnce) addNewRoms();
        if (resumedOnce && section != SETTINGS) showSection(section, true);   // fresh thumbnails after a game
        resumedOnce = true;
    }

    // ---- layout ----

    private void buildUi() {
        root = new FrameLayout(this);
        backdrop = new Backdrop(this);
        root.addView(backdrop, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(48), dp(24), dp(48), 0);
        root.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // header: big section title on the left, tabs on the right
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        headTitle = new TextView(this);
        headTitle.setTextSize(40);
        headTitle.setTypeface(Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC));
        headTitle.setLetterSpacing(0.06f);
        headSub = new TextView(this);
        headSub.setTextSize(14);
        titles.addView(headTitle);
        titles.addView(headSub);
        head.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        String[] names = {"PS1", "SEGA", "⚙  تنظیمات"};
        for (int i = 0; i < 3; i++) {
            final int s = i;
            TextView t = new TextView(this);
            t.setText(names[i]);
            t.setTextSize(18);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setPadding(dp(22), dp(8), dp(22), dp(8));
            t.setFocusable(true);
            t.setClickable(true);
            t.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean has) {
                    if (has && section != s) showSection(s, false);
                    styleTabs();
                }
            });
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showSection(s, false); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(10);
            head.addView(t, lp);
            tabs[i] = t;
        }
        col.addView(head);

        body = new ScrollView(this);
        body.setClipToPadding(false);
        body.setPadding(0, dp(18), 0, dp(36));
        body.setVerticalScrollBarEnabled(false);
        col.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        settingsView = buildSettings();
        setContentView(root);
    }

    private void styleTabs() {
        Theme th = THEMES[section];
        for (int i = 0; i < 3; i++) {
            TextView t = tabs[i];
            boolean sel = i == section, foc = t.isFocused();
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(22));
            g.setColor(sel ? th.accent : Color.argb(60, 255, 255, 255));
            if (foc) g.setStroke(dp(3), Color.WHITE);
            t.setBackground(g);
            t.setTextColor(sel ? Color.WHITE : th.muted);
            t.setScaleX(foc ? 1.08f : 1f);
            t.setScaleY(foc ? 1.08f : 1f);
        }
    }

    private void showSection(int s, boolean focusFirstCard) {
        section = s;
        prefs.edit().putInt("section", s).apply();
        Theme th = THEMES[s];
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{th.bgTop, th.bgBottom});
        root.setBackground(bg);
        backdrop.setSection(s, th);
        headTitle.setText(th.title);
        headTitle.setTextColor(s == SEGA ? Color.WHITE : th.text);
        headTitle.setShadowLayer(dp(6), 0, dp(2), s == SEGA ? th.accent : Color.BLACK);
        headSub.setText(th.sub);
        headSub.setTextColor(th.muted);
        styleTabs();

        body.removeAllViews();
        if (s == SETTINGS) {
            if (settingsView.getParent() != null) ((ViewGroup) settingsView.getParent()).removeView(settingsView);
            body.addView(settingsView);
            return;
        }
        List<String> list = new ArrayList<>();
        for (String id : ids) if (CartGames.isCart(id) == (s == SEGA)) list.add(id);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = null;
        View first = null;
        int n = list.size() + (s == PS1 ? 1 : 0);          // PS1: an "add a disc" card at the end
        for (int i = 0; i < n; i++) {
            if (i % COLS == 0) {
                row = new LinearLayout(this);
                row.setClipChildren(false);
                grid.addView(row);
            }
            View card = i < list.size() ? gameCard(list.get(i), th, i) : addCard(th);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(196), dp(160));
            lp.setMargins(dp(8), dp(10), dp(8), dp(10));
            row.addView(card, lp);
            if (first == null) first = card;
        }
        if (list.isEmpty() && s == SEGA) {
            TextView e = new TextView(this);
            e.setText("هیچ بازی سگا در فهرست نیست");
            e.setTextColor(th.muted);
            grid.addView(e);
        }
        grid.setClipChildren(false);
        body.addView(grid);
        if (focusFirstCard && first != null) first.requestFocus();
    }

    // ---- cards ----

    private View gameCard(final String id, final Theme th, int index) {
        final FrameLayout card = new FrameLayout(this);
        card.setFocusable(true);
        card.setClickable(true);
        card.setClipToOutline(true);
        GradientDrawable face = new GradientDrawable();
        face.setCornerRadius(dp(14));
        face.setColor(th.card);
        card.setBackground(face);

        // thumbnail, or a coloured placeholder with the game's initial
        Bitmap thumb = Thumbs.load(this, id, dp(196));
        int ph = th.placeholders.length > 0 ? th.placeholders[index % th.placeholders.length] : th.accent;
        if (thumb != null) {
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setImageBitmap(thumb);
            card.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            TextView big = new TextView(this);
            big.setGravity(Gravity.CENTER);
            big.setTextSize(54);
            big.setTypeface(Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC));
            big.setTextColor(Color.argb(200, 255, 255, 255));
            big.setText(initial(shortTitle(id)));
            big.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{ph, Color.rgb(Color.red(ph) / 3, Color.green(ph) / 3, Color.blue(ph) / 3)}));
            big.setPadding(0, 0, 0, dp(40));
            card.addView(big, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // badge (system) in the top-left corner
        TextView badge = new TextView(this);
        badge.setText(CartGames.isCart(id) ? "MD" : "PS1");
        badge.setTextSize(10);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(Color.WHITE);
        badge.setPadding(dp(7), dp(2), dp(7), dp(2));
        GradientDrawable bb = new GradientDrawable();
        bb.setCornerRadius(dp(8));
        bb.setColor(th.accent);
        badge.setBackground(bb);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        blp.setMargins(dp(8), dp(8), 0, 0);
        card.addView(badge, blp);

        // title strip at the bottom
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.VERTICAL);
        strip.setPadding(dp(10), dp(18), dp(10), dp(8));
        strip.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
            new int[]{Color.argb(235, 0, 0, 0), Color.argb(170, 0, 0, 0), Color.TRANSPARENT}));
        final TextView name = new TextView(this);
        name.setText(shortTitle(id));
        name.setTextColor(Color.WHITE);
        name.setTextSize(15);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        final TextView sub = new TextView(this);
        sub.setText(subTitle(id));
        sub.setTextColor(th.muted);
        sub.setTextSize(11);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        strip.addView(name);
        strip.addView(sub);
        card.addView(strip, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // focus ring (drawn over everything)
        final View ring = new View(this);
        card.addView(ring, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                GradientDrawable r = new GradientDrawable();
                r.setCornerRadius(dp(14));
                r.setColor(Color.TRANSPARENT);
                if (has) r.setStroke(dp(4), Color.WHITE);
                ring.setBackground(r);
                name.setSelected(has);
                v.animate().scaleX(has ? 1.1f : 1f).scaleY(has ? 1.1f : 1f).translationZ(has ? dp(12) : 0).setDuration(140).start();
            }
        });
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { launch(id); }
        });
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { confirmRemove(id); return true; }
        });

        if (!CartGames.isCart(id)) {                     // PS1: title and size from the server manifest
            final String base = prefs.getString("url", "");
            new Thread(new Runnable() {
                @Override public void run() {
                    String t, st;
                    try {
                        DiscFetcher f = new DiscFetcher(base, id);
                        f.loadCue();
                        t = f.title;
                        st = String.format(Locale.US, "%s  •  %d MB", id, f.sectors * DiscFetcher.SECTOR / 1048576);
                        prefs.edit().putString("title_" + id, t).apply();
                    } catch (Exception e) {
                        t = null;
                        st = "✕ " + e.getMessage();
                    }
                    final String ft = t, fs = st;
                    runOnUiThread(new Runnable() {
                        @Override public void run() { if (ft != null) name.setText(ft); sub.setText(fs); }
                    });
                }
            }).start();
        }
        return card;
    }

    private View addCard(Theme th) {
        final TextView card = new TextView(this);
        card.setFocusable(true);
        card.setClickable(true);
        card.setGravity(Gravity.CENTER);
        card.setText("＋\nافزودن دیسک\nAdd disc");
        card.setTextSize(16);
        card.setTextColor(th.muted);
        final GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(14));
        g.setColor(Color.argb(40, 255, 255, 255));
        g.setStroke(dp(2), Color.argb(90, 255, 255, 255), dp(8), dp(6));
        card.setBackground(g);
        card.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) {
                g.setStroke(dp(has ? 4 : 2), has ? Color.WHITE : Color.argb(90, 255, 255, 255), dp(8), dp(6));
                v.animate().scaleX(has ? 1.1f : 1f).scaleY(has ? 1.1f : 1f).setDuration(140).start();
            }
        });
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { askNewId(); }
        });
        return card;
    }

    private String shortTitle(String id) {
        if (CartGames.isCart(id)) return CartGames.find(id).name;
        String t = prefs.getString("title_" + id, null);
        return t != null ? t : id;
    }

    private String subTitle(String id) {
        if (CartGames.isCart(id)) return CartGames.find(id).credit;
        return id + "  …";
    }

    private static String initial(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isLetterOrDigit(s.charAt(i))) return String.valueOf(Character.toUpperCase(s.charAt(i)));
        return "?";
    }

    // ---- settings ----

    private View buildSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(16), dp(24), dp(16));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16));
        g.setColor(Color.argb(70, 255, 255, 255));
        box.setBackground(g);

        url = field(box, "آدرس سرور (Server URL)", prefs.getString("url", "http://"), InputType.TYPE_TEXT_VARIATION_URI);
        cache = field(box, "حافظهٔ کش به مگابایت (Cache MB)", String.valueOf(prefs.getInt("cacheMb", 32)), InputType.TYPE_CLASS_NUMBER);
        View.OnFocusChangeListener save = new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) { if (!has) saveSettings(); }
        };
        url.setOnFocusChangeListener(save);
        cache.setOnFocusChangeListener(save);

        final CheckBox fill = new CheckBox(this);
        fill.setText("تمام‌صفحه (Full screen) — خاموش = نسبت اصلی ۴:۳");
        fill.setTextColor(Color.WHITE);
        fill.setPadding(dp(8), dp(16), 0, dp(16));
        fill.setChecked(prefs.getBoolean("fill", true));
        fill.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean on) { prefs.edit().putBoolean("fill", on).apply(); }
        });
        box.addView(fill);

        if (Native.hasSwan(this)) {                     // PS1 on SwanStation: GPU 3D in HD, but slower on this TV
            final CheckBox swan = new CheckBox(this);
            swan.setText("PS1 با گرافیک HD (کندتر) — سه‌بعدی واضح‌تر، ولی بازی ممکن است آهسته شود");
            swan.setTextColor(Color.WHITE);
            swan.setPadding(dp(8), dp(16), 0, dp(16));
            swan.setChecked(prefs.getBoolean("swan", false));
            swan.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton b, boolean on) { prefs.edit().putBoolean("swan", on).apply(); }
            });
            box.addView(swan);
        }

        final TextView filter = new TextView(this);
        filter.setFocusable(true);
        filter.setClickable(true);
        filter.setTextColor(Color.WHITE);
        filter.setTextSize(16);
        filter.setPadding(dp(16), dp(12), dp(16), dp(12));
        final Runnable showFilter = new Runnable() {
            @Override public void run() {
                filter.setText("کیفیت تصویر:  ◀  " + EmuActivity.FILTER_NAMES[prefs.getInt("filter", 0)] + "  ▶     (OK = تغییر  •  در بازی: دکمهٔ زرد)");
            }
        };
        showFilter.run();
        final GradientDrawable fb = new GradientDrawable();
        fb.setCornerRadius(dp(12));
        fb.setColor(Color.argb(50, 255, 255, 255));
        filter.setBackground(fb);
        filter.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean has) { fb.setStroke(has ? dp(3) : 0, Color.WHITE); }
        });
        filter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                prefs.edit().putInt("filter", (prefs.getInt("filter", 0) + 1) % EmuActivity.FILTER_NAMES.length).apply();
                showFilter.run();
            }
        });
        box.addView(filter, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView help = new TextView(this);
        help.setTextColor(Color.LTGRAY);
        help.setPadding(0, dp(12), 0, 0);
        help.setLineSpacing(0, 1.3f);
        help.setText("کنترل: دسته (Gamepad) یا ریموت — OK=×  Back=○  Menu=Start  •  سگا: Back=Start\n"
            + "نگه‌داشتن طولانی Back = خروج  •  Info / دکمهٔ قرمز = نمایش آمار  •  دکمهٔ سبز = تمام‌صفحه / ۴:۳\n"
            + "در فهرست بازی‌ها: نگه‌داشتن طولانی OK روی یک بازی = حذف از فهرست");
        box.addView(help);
        return box;
    }

    private EditText field(LinearLayout parent, String label, String value, int inputType) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(Color.LTGRAY);
        l.setPadding(0, dp(12), 0, 0);
        parent.addView(l);
        EditText e = new EditText(this);
        e.setText(value);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | inputType);
        e.setTextColor(Color.WHITE);
        parent.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private void askNewId() {
        final EditText e = new EditText(this);
        e.setHint("شناسهٔ دیسک روی سرور (Disc ID)");
        e.setSingleLine(true);
        new AlertDialog.Builder(this)
            .setTitle("افزودن دیسک PS1")
            .setView(e)
            .setPositiveButton("افزودن", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    String id = e.getText().toString().trim();
                    if (id.isEmpty() || ids.contains(id)) return;
                    ids.add(id);
                    saveIds();
                    showSection(CartGames.isCart(id) ? SEGA : PS1, true);
                }
            })
            .setNegativeButton("انصراف", null)
            .show();
    }

    private void saveIds() { prefs.edit().putString("ids", TextUtils.join(",", ids)).apply(); }

    private int saveSettings() {
        int cacheMb;
        try { cacheMb = Math.max(4, Math.min(512, Integer.parseInt(cache.getText().toString().trim()))); }
        catch (NumberFormatException e) { cacheMb = 32; }
        prefs.edit().putString("url", url.getText().toString().trim()).putInt("cacheMb", cacheMb).apply();
        return cacheMb;
    }

    private void confirmRemove(final String id) {
        new AlertDialog.Builder(this)
            .setMessage("حذف «" + shortTitle(id) + "» از فهرست؟")
            .setPositiveButton("حذف", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) { ids.remove(id); saveIds(); showSection(section, true); }
            })
            .setNegativeButton("انصراف", null)
            .show();
    }

    private void launch(String id) {
        int cacheMb = saveSettings();
        Intent i = new Intent(this, EmuActivity.class);
        i.putExtra("url", url.getText().toString().trim()).putExtra("id", id).putExtra("cacheMb", cacheMb)
            .putExtra("fill", prefs.getBoolean("fill", true)).putExtra("filter", prefs.getInt("filter", 0))
            .putExtra("swan", prefs.getBoolean("swan", false)).putExtra("hdScale", prefs.getInt("hdScale", 0));
        inGame = true;
        startActivity(i);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // From the top row of cards, UP goes to the current section's tab.
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP) {
            View f = getCurrentFocus();
            if (f != null && f.getParent() instanceof LinearLayout && body.getChildCount() > 0
                && body.getChildAt(0) instanceof LinearLayout && ((LinearLayout) body.getChildAt(0)).getChildAt(0) == f.getParent()) {
                tabs[section].requestFocus();
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    /** Decorative background motifs drawn behind everything. */
    private static final class Backdrop extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF r = new RectF();
        private int section;
        private Theme theme;

        Backdrop(Context c) { super(c); }

        void setSection(int s, Theme t) { section = s; theme = t; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            if (theme == null) return;
            int w = getWidth(), h = getHeight();
            float u = h / 100f;
            if (section == PS1) {
                // large faint outline shapes drifting across the screen
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(u * 0.9f);
                float[][] spots = {{0.08f, 0.82f, 10}, {0.92f, 0.18f, 13}, {0.78f, 0.86f, 8}, {0.30f, 0.12f, 6}, {0.55f, 0.95f, 11}, {0.98f, 0.62f, 7}};
                for (int i = 0; i < spots.length; i++) {
                    float x = spots[i][0] * w, y = spots[i][1] * h, s = spots[i][2] * u;
                    p.setColor(withAlpha(theme.placeholders[i % theme.placeholders.length], 40));
                    switch (i % 4) {
                        case 0:
                            path.reset();
                            path.moveTo(x, y - s);
                            path.lineTo(x + s * 0.95f, y + s * 0.7f);
                            path.lineTo(x - s * 0.95f, y + s * 0.7f);
                            path.close();
                            c.drawPath(path, p);
                            break;
                        case 1: c.drawCircle(x, y, s, p); break;
                        case 2:
                            c.drawLine(x - s * 0.8f, y - s * 0.8f, x + s * 0.8f, y + s * 0.8f, p);
                            c.drawLine(x - s * 0.8f, y + s * 0.8f, x + s * 0.8f, y - s * 0.8f, p);
                            break;
                        default: r.set(x - s * 0.8f, y - s * 0.8f, x + s * 0.8f, y + s * 0.8f); c.drawRect(r, p); break;
                    }
                }
            } else if (section == SEGA) {
                // speed stripes from the right edge and a field of small stars
                p.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 6; i++) {
                    p.setColor(i % 2 == 0 ? withAlpha(theme.accent, 36) : Color.argb(22, 80, 150, 255));
                    path.reset();
                    float y0 = h * (0.15f + i * 0.13f), th = u * (2 + i % 3);
                    path.moveTo(w, y0);
                    path.lineTo(w * 0.35f, y0 + h * 0.25f);
                    path.lineTo(w * 0.35f, y0 + h * 0.25f + th);
                    path.lineTo(w, y0 + th * 2.5f);
                    path.close();
                    c.drawPath(path, p);
                }
                p.setColor(Color.argb(70, 200, 220, 255));
                long seed = 7;
                for (int i = 0; i < 90; i++) {
                    seed = seed * 6364136223846793005L + 1442695040888963407L;
                    float x = ((seed >>> 33) % 10000) / 10000f * w;
                    seed = seed * 6364136223846793005L + 1442695040888963407L;
                    float y = ((seed >>> 33) % 10000) / 10000f * h;
                    c.drawCircle(x, y, u * (0.12f + (i % 3) * 0.08f), p);
                }
            }
        }

        private static int withAlpha(int c, int a) { return Color.argb(a, Color.red(c), Color.green(c), Color.blue(c)); }
    }

    /** Game thumbnails: files/thumbs/<id>.png (written by EmuActivity when a game is closed). */
    static final class Thumbs {
        private Thumbs() {}

        static File file(Context c, String id) {
            File base = c.getExternalFilesDir(null);
            File d = new File(base != null ? base : c.getFilesDir(), "thumbs");
            d.mkdirs();
            return new File(d, id + ".png");
        }

        static Bitmap load(Context c, String id, int widthPx) {
            File f = file(c, id);
            if (!f.isFile()) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            int sample = 1;
            while (o.outWidth / (sample * 2) >= widthPx) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getPath(), o);
        }
    }
}
