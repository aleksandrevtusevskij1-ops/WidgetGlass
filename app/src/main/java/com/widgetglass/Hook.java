package com.widgetglass;

import android.app.WallpaperManager;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetProviderInfo;
import android.content.*;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.*;

import java.io.*;
import java.util.*;

import de.robv.android.xposed.*;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    private static final String KWGT = "org.kustom.widget";
    private static final String DIR = "Pictures/WidgetGlass/";

    /** Состояние одного виджета; поля читаются и из фонового потока. */
    private static class State {
        volatile Rect rect;
        volatile String path;
    }

    // ключ: appWidgetId, порядок задаёт номера img1, img2...
    private final Map<Integer, State> widgets = Collections.synchronizedMap(new TreeMap<>());
    private final Set<View> hooked = Collections.newSetFromMap(new WeakHashMap<>());
    private Handler worker;
    private Context app;
    private Bitmap wallpaper; // только в фоновом потоке

    private static void log(String s) {
        android.util.Log.i("WidgetGlass", s);
        XposedBridge.log("WidgetGlass: " + s);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!lp.packageName.equals("com.transsion.hilauncher")) return;
        log("1. модуль загружен в лаунчер");
        XposedHelpers.findAndHookMethod(AppWidgetHostView.class, "setAppWidget",
                int.class, AppWidgetProviderInfo.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                AppWidgetProviderInfo info = (AppWidgetProviderInfo) p.args[1];
                if (info != null) log("2. виджет " + info.provider.flattenToShortString());
                if (info == null || !KWGT.equals(info.provider.getPackageName())) return;
                watch((AppWidgetHostView) p.thisObject, (int) p.args[0]);
            }
        });
        // запасной путь, если setAppWidget не вызвался
        XposedHelpers.findAndHookMethod(AppWidgetHostView.class, "updateAppWidget",
                android.widget.RemoteViews.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                AppWidgetHostView v = (AppWidgetHostView) p.thisObject;
                AppWidgetProviderInfo info = v.getAppWidgetInfo();
                if (info == null || !KWGT.equals(info.provider.getPackageName())) return;
                watch(v, v.getAppWidgetId());
            }
        });
    }

    private void init(Context c) {
        if (worker != null) return;
        app = c.getApplicationContext();
        HandlerThread t = new HandlerThread("WidgetGlass");
        t.start();
        worker = new Handler(t.getLooper());
        app.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                worker.postDelayed(() -> {
                    wallpaper = null;
                    for (Integer id : ids()) render(id);
                }, 1500);
            }
        }, new IntentFilter(Intent.ACTION_WALLPAPER_CHANGED), Context.RECEIVER_EXPORTED);
    }

    private List<Integer> ids() {
        synchronized (widgets) { return new ArrayList<>(widgets.keySet()); }
    }

    private void watch(AppWidgetHostView v, int id) {
        if (!hooked.add(v)) return;
        log("3. слежу за виджетом KWGT " + id);
        init(v.getContext());
        final Runnable apply = () -> worker.post(() -> render(id));
        final ViewTreeObserver.OnPreDrawListener draw = () -> {
            Rect r = position(v);
            if (r == null) return true;
            State s = widgets.computeIfAbsent(id, k -> new State());
            if (!r.equals(s.rect)) {
                s.rect = r;
                log("4. координаты " + r);
                v.removeCallbacks(apply);
                v.postDelayed(apply, 700);
            }
            return true;
        };
        // при возврате на рабочий стол отправляем значения ещё раз
        final ViewTreeObserver.OnWindowFocusChangeListener focus = has -> {
            if (has) worker.post(this::send);
        };
        View.OnAttachStateChangeListener attach = new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                view.getViewTreeObserver().addOnPreDrawListener(draw);
                view.getViewTreeObserver().addOnWindowFocusChangeListener(focus);
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                view.getViewTreeObserver().removeOnPreDrawListener(draw);
                view.getViewTreeObserver().removeOnWindowFocusChangeListener(focus);
            }
        };
        v.addOnAttachStateChangeListener(attach);
        if (v.isAttachedToWindow()) attach.onViewAttachedToWindow(v);
    }

    /** Положение виджета на экране без учёта перелистывания страниц. */
    private Rect position(View v) {
        if (v.getWidth() == 0 || v.getHeight() == 0) return null;
        int x = 0, y = 0;
        View cur = v;
        while (cur.getParent() instanceof View) {
            View parent = (View) cur.getParent();
            if (isPager(parent)) {
                int[] o = new int[2];
                parent.getLocationOnScreen(o);
                x += o[0];
                y += o[1] + cur.getTop(); // cur здесь страница, её left не считаем
                int l = x + v.getPaddingLeft(), t = y + v.getPaddingTop();
                return new Rect(l, t,
                        x + v.getWidth() - v.getPaddingRight(),
                        y + v.getHeight() - v.getPaddingBottom());
            }
            x += cur.getLeft() - parent.getScrollX();
            y += cur.getTop() - parent.getScrollY();
            cur = parent;
        }
        // рабочий стол не опознан: берём положение на экране, только целиком видимое
        int[] o = new int[2];
        v.getLocationOnScreen(o);
        DisplayMetrics m = v.getResources().getDisplayMetrics();
        if (o[0] < 0 || o[1] < 0 || o[0] + v.getWidth() > m.widthPixels) return null;
        return new Rect(o[0] + v.getPaddingLeft(), o[1] + v.getPaddingTop(),
                o[0] + v.getWidth() - v.getPaddingRight(),
                o[1] + v.getHeight() - v.getPaddingBottom());
    }

    private static boolean isPager(View v) {
        for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass()) {
            String n = c.getSimpleName();
            if (n.contains("Workspace") || n.contains("PagedView")) return true;
        }
        return false;
    }

    private Bitmap loadWallpaper() {
        Bitmap src = null;
        try (ParcelFileDescriptor fd = WallpaperManager.getInstance(app)
                .getWallpaperFile(WallpaperManager.FLAG_SYSTEM)) {
            if (fd != null) src = BitmapFactory.decodeFileDescriptor(fd.getFileDescriptor());
        } catch (Throwable e) {
            log("прямое чтение обоев запрещено: " + e);
        }
        if (src == null) {
            try {
                java.lang.Process p = Runtime.getRuntime()
                        .exec(new String[]{"su", "-c", "cat /data/system/users/0/wallpaper"});
                try (InputStream in = p.getInputStream()) {
                    src = BitmapFactory.decodeStream(in);
                }
                log("su завершился с кодом " + p.waitFor());
            } catch (Throwable e) {
                log("su не сработал: " + e);
            }
        }
        if (src == null) {
            log("обои прочитать не удалось");
            return null;
        }
        log("5. обои " + src.getWidth() + "x" + src.getHeight());
        // подгоняем под экран так же, как система: заполнить и обрезать по центру
        DisplayMetrics m = new DisplayMetrics();
        app.getSystemService(WindowManager.class).getDefaultDisplay().getRealMetrics(m);
        Bitmap out = Bitmap.createBitmap(m.widthPixels, m.heightPixels, Bitmap.Config.ARGB_8888);
        float s = Math.max((float) m.widthPixels / src.getWidth(), (float) m.heightPixels / src.getHeight());
        Matrix mx = new Matrix();
        mx.postScale(s, s);
        mx.postTranslate((m.widthPixels - src.getWidth() * s) / 2, (m.heightPixels - src.getHeight() * s) / 2);
        new Canvas(out).drawBitmap(src, mx, new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    private void render(int id) {
        try {
            State st = widgets.get(id);
            if (st == null || st.rect == null) return;
            if (wallpaper == null) wallpaper = loadWallpaper();
            if (wallpaper == null) return;
            Rect r = new Rect(st.rect);
            if (!r.intersect(0, 0, wallpaper.getWidth(), wallpaper.getHeight())) return;
            Bitmap crop = Bitmap.createBitmap(wallpaper, r.left, r.top, r.width(), r.height());
            String path = save(id, crop);
            log("6. картинка " + path);
            if (path != null) {
                st.path = path;
                send();
            }
        } catch (Throwable e) {
            log("ошибка: " + e);
        }
    }

    /** Новое имя каждый раз, иначе KWGT покажет картинку из кэша. */
    private String save(int id, Bitmap b) throws IOException {
        ContentResolver cr = app.getContentResolver();
        Uri base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String prefix = "w" + id + "_";
        List<Uri> old = new ArrayList<>();
        try (Cursor c = cr.query(base, new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                new String[]{prefix + "%", DIR}, null)) {
            while (c != null && c.moveToNext()) old.add(ContentUris.withAppendedId(base, c.getLong(0)));
        }
        String name = prefix + System.currentTimeMillis() + ".png";
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, DIR);
        Uri uri = cr.insert(base, v);
        if (uri == null) return null;
        try (OutputStream o = cr.openOutputStream(uri)) {
            b.compress(Bitmap.CompressFormat.PNG, 100, o);
        }
        for (Uri u : old) cr.delete(u, null, null);
        return "file:///storage/emulated/0/" + DIR + name;
    }

    private void send() {
        int n = 0;
        for (Integer id : ids()) {
            State s = widgets.get(id);
            if (s == null || s.path == null) continue;
            n++;
            Rect r = s.rect;
            List<String> names = new ArrayList<>(), values = new ArrayList<>();
            String[] keys = {"img", "x", "y", "w", "h"};
            String[] vals = {s.path, "" + r.left, "" + r.top, "" + r.width(), "" + r.height()};
            for (int i = 0; i < keys.length; i++) {
                names.add(keys[i] + n);
                values.add(vals[i]);
                if (n == 1) { // без номера: первый виджет
                    names.add(keys[i]);
                    values.add(vals[i]);
                }
            }
            Intent it = new Intent("org.kustom.action.SEND_VAR").setPackage(KWGT);
            it.putExtra("org.kustom.action.EXT_NAME", "glass");
            it.putExtra("org.kustom.action.VAR_NAME_ARRAY", names.toArray(new String[0]));
            it.putExtra("org.kustom.action.VAR_VALUE_ARRAY", values.toArray(new String[0]));
            app.sendBroadcast(it);
            log("7. отправлено в KWGT");
        }
    }
}
