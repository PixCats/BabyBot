package baby.bot.app

import baby.bot.app.BuildConfig

/**
 * AdMob configuration.
 *
 * While developing AND during closed testing we ALWAYS use Google's test IDs.
 * Serving REAL ads to a small closed-tester pool generates the exact
 * low-volume, repeat-device traffic pattern AdMob's anti-fraud system flags
 * as invalid - it can get your account suspended even though your intentions
 * are clean. Closed-testing builds are RELEASE builds, so a plain
 * BuildConfig.DEBUG check is NOT enough to keep them safe.
 *
 * When you're ready to ship to PRODUCTION (not closed testing):
 *   1. Put your real App ID + Banner Unit ID below, and the App ID into AndroidManifest.xml.
 *   2. Set USE_REAL_ADS = true.
 *   3. Build the production release - it will use the real IDs.
 * Leave USE_REAL_ADS = false for ALL development and closed-testing builds.
 */
object AdsConfig {

    // MASTER SWITCH. false = test ads everywhere (safe for dev + closed test).
    // Flip to true ONLY for the real production release. Keep false otherwise.
    private const val USE_REAL_ADS = false

    // Google's official test IDs - safe to click, never hit your account.
    private const val TEST_APP_ID = "ca-app-pub-3940256099942544~3347511713"
    private const val TEST_ADAPTIVE_BANNER_UNIT_ID = "ca-app-pub-3940256099942544/9214589741"

    // Put your own IDs here for production (these are Google's test IDs too).
    // The app ID has to go into AndroidManifest.xml as well.
    private const val PROD_APP_ID = "ca-app-pub-3940256099942544~3347511713"
    private const val PROD_ADAPTIVE_BANNER_UNIT_ID = "ca-app-pub-3940256099942544/9214589741"

    // Real IDs require BOTH the master switch on AND a non-debug build, so a
    // stray debug run can never accidentally serve real ads.
    private val useReal: Boolean
        get() = USE_REAL_ADS && !BuildConfig.DEBUG

    val APP_ID: String
        get() = if (useReal) PROD_APP_ID else TEST_APP_ID

    val BANNER_UNIT_ID: String
        get() = if (useReal) PROD_ADAPTIVE_BANNER_UNIT_ID else TEST_ADAPTIVE_BANNER_UNIT_ID
}
