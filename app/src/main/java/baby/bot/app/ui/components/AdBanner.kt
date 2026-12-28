package baby.bot.app.ui.components

import android.content.res.Configuration
import android.util.DisplayMetrics
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import baby.bot.app.AdsConfig
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.LoadAdError

/**
 * AdMob adaptive banner. Fills available width, height is whatever the
 * adaptive banner size decides based on screen width.
 *
 * If the ad fails to load the banner collapses to 0dp so there's no empty bar.
 */
@Composable
fun AdBanner(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val configuration: Configuration = LocalConfiguration.current

    var adHeight by remember { mutableStateOf(0) }
    var adFailed by remember { mutableStateOf(false) }

    // Compute adaptive banner size for current screen width.
    val adSize = remember(configuration.screenWidthDp) {
        val widthDp = configuration.screenWidthDp
        AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(ctx, widthDp)
    }

    if (adFailed) {
        // Collapse when ad fails to load
        return
    }

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .then(if (adHeight > 0) Modifier.height(adHeight.dp) else Modifier),
        factory = { context ->
            AdView(context).apply {
                setAdSize(adSize)
                adUnitId = AdsConfig.BANNER_UNIT_ID
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                adListener = object : AdListener() {
                    override fun onAdLoaded() {
                        adHeight = adSize.height
                        adFailed = false
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        adFailed = true
                    }
                }
                loadAd(AdRequest.Builder().build())
            }
        }
    )
}
