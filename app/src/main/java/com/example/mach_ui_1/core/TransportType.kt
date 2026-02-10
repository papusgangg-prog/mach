package com.example.mach_ui_1.core

/**
 * Available wireless transport types in the MACH mesh network.
 * Ordered by preference: Wi-Fi Aware > Wi-Fi Direct > BLE.
 */
enum class TransportType(val displayName: String, val maxPayloadBytes: Int) {
    /** Wi-Fi Aware (Neighbor Awareness Networking) — preferred for high-throughput. */
    WIFI_AWARE("Wi-Fi Aware", 1_048_576),   // ~1 MB practical limit per message

    /** Wi-Fi Direct (P2P Group) — fallback when Aware unavailable. */
    WIFI_DIRECT("Wi-Fi Direct", 1_048_576), // ~1 MB practical limit per message

    /** Bluetooth Low Energy — always available, limited payload. */
    BLE("Bluetooth LE", 200);                // ~200 bytes practical for extended ads

    companion object {
        /** Priority order for ATSE fallback chain. */
        val priorityOrder = listOf(WIFI_AWARE, WIFI_DIRECT, BLE)
    }
}
