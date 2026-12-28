package tvport;

import java.util.Set;
import java.util.HashSet;

final class AndroidApi {
    private static final Set<String> METHODS = new HashSet<>();

    static {
        add("java/lang/Object", "<init>()V");
        add("android/app/Activity", "<init>()V", "onCreate(Landroid/os/Bundle;)V", "onStart()V", "onResume()V", "onPause()V", "finish()V",
                "setContentView(I)V", "setContentView(Landroid/view/View;)V", "findViewById(I)Landroid/view/View;",
                "getResources()Landroid/content/res/Resources;", "getString(I)Ljava/lang/String;", "getPackageName()Ljava/lang/String;",
                "getBaseContext()Landroid/content/Context;",
                "getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;",
                "getWindow()Landroid/view/Window;", "requestWindowFeature(I)Z",
                "getPreferences(I)Landroid/content/SharedPreferences;",
                "getIntent()Landroid/content/Intent;", "getSystemService(Ljava/lang/String;)Ljava/lang/Object;");
        add("android/content/Context", "getResources()Landroid/content/res/Resources;", "getString(I)Ljava/lang/String;", "getPackageName()Ljava/lang/String;",
                "getBaseContext()Landroid/content/Context;",
                "getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;",
                "getSystemService(Ljava/lang/String;)Ljava/lang/Object;");
        add("android/content/res/Resources", "getString(I)Ljava/lang/String;", "getColor(I)I");
        add("android/content/SharedPreferences", "getInt(Ljava/lang/String;I)I",
                "getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", "getBoolean(Ljava/lang/String;Z)Z",
                "edit()Landroid/content/SharedPreferences$Editor;");
        add("android/content/SharedPreferences$Editor", "putInt(Ljava/lang/String;I)Landroid/content/SharedPreferences$Editor;",
                "putString(Ljava/lang/String;Ljava/lang/String;)Landroid/content/SharedPreferences$Editor;",
                "putBoolean(Ljava/lang/String;Z)Landroid/content/SharedPreferences$Editor;", "apply()V", "commit()Z");
        add("android/preference/PreferenceManager", "getDefaultSharedPreferences(Landroid/content/Context;)Landroid/content/SharedPreferences;");
        add("android/util/Log", "d(Ljava/lang/String;Ljava/lang/String;)I");
        add("android/content/Intent", "getExtras()Landroid/os/Bundle;");
        add("android/os/Bundle", "getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
        add("android/view/Window", "getAttributes()Landroid/view/WindowManager$LayoutParams;",
                "setAttributes(Landroid/view/WindowManager$LayoutParams;)V", "getDecorView()Landroid/view/View;",
                "addFlags(I)V", "clearFlags(I)V", "setFlags(II)V");
        add("android/os/PowerManager", "newWakeLock(ILjava/lang/String;)Landroid/os/PowerManager$WakeLock;");
        add("android/graphics/Color", "parseColor(Ljava/lang/String;)I", "rgb(III)I", "argb(IIII)I");
        for (String view : new String[]{"android/view/View", "android/view/ViewGroup", "android/widget/LinearLayout",
                "android/widget/FrameLayout", "android/widget/RelativeLayout", "android/widget/TextView",
                "android/widget/Button", "android/widget/EditText", "android/widget/VideoView"}) {
            add(view, "<init>(Landroid/content/Context;)V", "setBackgroundColor(I)V", "setId(I)V", "getId()I",
                    "findViewById(I)Landroid/view/View;", "setVisibility(I)V", "getVisibility()I",
                    "setOnClickListener(Landroid/view/View$OnClickListener;)V",
                    "setOnLongClickListener(Landroid/view/View$OnLongClickListener;)V",
                    "setOnTouchListener(Landroid/view/View$OnTouchListener;)V", "setSystemUiVisibility(I)V",
                    "setEnabled(Z)V", "setClickable(Z)V", "setKeepScreenOn(Z)V", "setPadding(IIII)V");
        }
        for (String group : new String[]{"android/view/ViewGroup", "android/widget/LinearLayout",
                "android/widget/FrameLayout", "android/widget/RelativeLayout"}) {
            add(group, "addView(Landroid/view/View;)V", "removeView(Landroid/view/View;)V");
        }
        add("android/widget/LinearLayout", "setOrientation(I)V");
        for (String text : new String[]{"android/widget/TextView", "android/widget/Button", "android/widget/EditText"}) {
            add(text, "setText(Ljava/lang/CharSequence;)V", "setText(I)V", "getText()Ljava/lang/CharSequence;",
                    "setTextSize(F)V", "setTextColor(I)V", "setGravity(I)V", "setHint(Ljava/lang/CharSequence;)V");
        }
        add("android/widget/EditText", "getText()Landroid/text/Editable;");
        add("android/widget/VideoView", "<init>(Landroid/content/Context;)V", "setVideoPath(Ljava/lang/String;)V",
                "setVideoURI(Landroid/net/Uri;)V", "start()V", "pause()V", "isPlaying()Z", "seekTo(I)V",
                "getDuration()I", "getCurrentPosition()I", "setMediaController(Landroid/widget/MediaController;)V");
        add("android/net/Uri", "parse(Ljava/lang/String;)Landroid/net/Uri;");
        add("android/widget/MediaController", "<init>(Landroid/content/Context;)V", "setAnchorView(Landroid/view/View;)V");
        add("android/view/GestureDetector", "<init>(Landroid/view/GestureDetector$OnGestureListener;)V",
                "<init>(Landroid/content/Context;Landroid/view/GestureDetector$OnGestureListener;)V",
                "onTouchEvent(Landroid/view/MotionEvent;)Z",
                "setOnDoubleTapListener(Landroid/view/GestureDetector$OnDoubleTapListener;)V");
        add("android/view/GestureDetector$SimpleOnGestureListener", "<init>()V");
        add("android/view/MotionEvent", "getX()F", "getY()F", "getAction()I", "getActionMasked()I");
        add("java/lang/StringBuilder", "<init>()V", "<init>(Ljava/lang/String;)V", "toString()Ljava/lang/String;",
                "append(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                "append(Ljava/lang/CharSequence;)Ljava/lang/StringBuilder;",
                "append(I)Ljava/lang/StringBuilder;", "append(Z)Ljava/lang/StringBuilder;",
                "append(C)Ljava/lang/StringBuilder;", "append(F)Ljava/lang/StringBuilder;");
        add("java/lang/String", "length()I", "equals(Ljava/lang/Object;)Z", "charAt(I)C", "toString()Ljava/lang/String;",
                "concat(Ljava/lang/String;)Ljava/lang/String;", "valueOf(I)Ljava/lang/String;",
                "valueOf(Z)Ljava/lang/String;", "valueOf(C)Ljava/lang/String;",
                "valueOf(F)Ljava/lang/String;");
        add("java/lang/CharSequence", "length()I", "charAt(I)C", "toString()Ljava/lang/String;");
        add("android/text/Editable", "toString()Ljava/lang/String;", "length()I", "charAt(I)C");
        add("java/lang/Integer", "toString(I)Ljava/lang/String;", "parseInt(Ljava/lang/String;)I");
        add("java/lang/Math", "abs(I)I", "abs(F)F", "max(II)I", "min(II)I");
    }

    private static void add(String owner, String... signatures) {
        for (String signature : signatures) {
            METHODS.add("L" + owner + ";->" + signature);
        }
    }

    static boolean supports(String fullKey) {
        return METHODS.contains(fullKey);
    }

    static boolean supportsConstruction(String descriptor) {
        return METHODS.stream().anyMatch(key -> key.startsWith(descriptor + "-><init>("));
    }

    static boolean isStatic(String fullKey) {
        return supports(fullKey) && (fullKey.startsWith("Ljava/lang/Integer;->")
                || fullKey.startsWith("Ljava/lang/Math;->")
                || fullKey.startsWith("Landroid/graphics/Color;->")
                || fullKey.startsWith("Ljava/lang/String;->valueOf(")
                || fullKey.startsWith("Landroid/net/Uri;->parse(")
                || fullKey.startsWith("Landroid/preference/PreferenceManager;->")
                || fullKey.startsWith("Landroid/util/Log;->"));
    }

    private AndroidApi() {}
}
