package android.content;

/**
 * Test-only definition of the two Android types {@link com.aem.store.AemActivityStore}
 * uses, so its rules can be compiled and executed on a plain JDK.
 *
 * These files are never shipped and never compiled into the APK: the Gradle build
 * compiles the store against the real `android.jar`, which is the check that the
 * store only uses APIs that actually exist. This tree only makes the *logic*
 * executable in CI without an emulator.
 */
public interface SharedPreferences {
    String getString(String key, String fallback);

    Editor edit();

    interface Editor {
        Editor putString(String key, String value);

        Editor remove(String key);

        boolean commit();

        void apply();
    }
}
