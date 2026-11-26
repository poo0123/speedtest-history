package io.github.poo0123.speedhistory

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import java.net.Inet6Address

/**
 * この端末で今つながっているモバイル回線の SIM 名（povo・au など）と、その回線のアドレス帯を読み取る。
 * Speedtest の結果には SIM の情報がないため、ここで覚えた「アドレス帯 → SIM」を使って結果を SIM ごとに分ける。
 * 端末の電話番号などは読まず、SIM のオペレーター名とモバイル回線の IPv6 アドレスだけを使う。
 */
object SimDetector {
    fun current(context: Context): List<ResultDb.SimPool> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        val found = mutableListOf<ResultDb.SimPool>()
        for (network in networks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            // 通話用（IMS）の回線は別のアドレス帯を使い、Speedtest の測定には使われないので除く
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) continue
            val simName = runCatching { tm.createForSubscriptionId(subscriptionOf(caps)).simOperatorName }.getOrNull().orEmpty()
            val sim = CarrierGuess.simLabel(simName) ?: continue
            val addresses = cm.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
            for (address in addresses.filterIsInstance<Inet6Address>()) {
                val ip = address.hostAddress?.substringBefore('%') ?: continue
                val parent = CarrierGuess.orgFor(ip)?.let { CarrierGuess.majorFromOrg(it) } ?: continue
                found += ResultDb.SimPool(CarrierGuess.poolOf(CarrierGuess.prefixOf(ip)), sim, parent, "device")
            }
        }
        Log.i(MainActivity.TAG, "sim pools on this device: $found")
        return found.distinct()
    }

    /** モバイル回線がどの SIM のものか。分からなければデータ通信に使う SIM */
    private fun subscriptionOf(caps: NetworkCapabilities): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.let { return it.subscriptionId }
        }
        return SubscriptionManager.getDefaultDataSubscriptionId()
    }
}

