package io.github.poo0123.speedhistory

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

/** 緯度経度から住所（地名検索用）を求める。端末標準の Geocoder を使う */
class LocationHelper(private val context: Context) {

    fun available() = Geocoder.isPresent()

    suspend fun address(lat: Double, lon: Double): String = withContext(Dispatchers.IO) {
        if (!Geocoder.isPresent()) return@withContext ""
        val geocoder = Geocoder(context, Locale.JAPAN)
        val list: List<Address>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            withTimeoutOrNull(10_000) {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) { if (cont.isActive) cont.resume(addresses) }
                        override fun onError(errorMessage: String?) { if (cont.isActive) cont.resume(emptyList()) }
                    })
                }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { geocoder.getFromLocation(lat, lon, 1) }.getOrNull()
        }
        val a = list?.firstOrNull() ?: return@withContext ""
        // 住所行（例：日本、〒100-0000 東京都見本区例町１丁目２）から国名・郵便番号を除く
        a.getAddressLine(0).orEmpty()
            .replace(Regex("^日本[、,]?\\s*"), "")
            .replace(Regex("^〒?\\d{3}-\\d{4}\\s*"), "")
            .trim()
            .ifBlank { listOfNotNull(a.adminArea, a.locality, a.subLocality, a.thoroughfare).distinct().joinToString("") }
    }
}
