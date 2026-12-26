package com.sandors.mirrorcast.receiver.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

class NsdAdvertiser(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val registered = AtomicBoolean(false)
    private val listener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) {
            Log.i(TAG, "advertising ${info.serviceName}")
        }
        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            registered.set(false)
            Log.e(TAG, "register failed $errorCode")
        }
        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
    }

    fun start(port: Int, name: String) {
        if (!registered.compareAndSet(false, true)) return
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = Wire.SERVICE_TYPE
            this.port = port
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            registered.set(false)
            Log.e(TAG, "registerService threw", e)
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        try {
            nsd.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "SandorsAdv"
    }
}
