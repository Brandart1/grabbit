package android.text;

/**
 * JVM unit tests only: media3's Format/muxer call TextUtils, which the mockable
 * android.jar doesn't implement. Test classes come first on the classpath.
 */
public final class TextUtils {
    private TextUtils() {}

    public static boolean isEmpty(CharSequence s) {
        return s == null || s.length() == 0;
    }

    public static boolean equals(CharSequence a, CharSequence b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.toString().contentEquals(b);
    }
}
