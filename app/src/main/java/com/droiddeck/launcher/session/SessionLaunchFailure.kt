package com.droiddeck.launcher.session

enum class SessionLaunchFailure {
    INET_SOCKET_BLOCKED,
    STEAM_ILLEGAL_INSTRUCTION,
    VULKAN_DEVICE_MISSING,
    GPU_DEVICE_LOST;

    companion object {
        private val ANSI = Regex("\u001b\\[[0-?]*[ -/]*[@-~]")
        private val STEAM_EXIT = Regex("== steam exited rc=(\\d+)")

        fun find(lines: Sequence<String>): SessionLaunchFailure? {
            var steamStarted = false
            var inetBlocked = false
            var illegalInstruction = false
            var missingDevice = false
            var deviceLost = false
            lines.forEach { raw ->
                val line = ANSI.replace(raw, "").trim()
                when {
                    line.startsWith("== droiddeck-session ") -> {
                        steamStarted = false
                        inetBlocked = false
                        illegalInstruction = false
                        missingDevice = false
                        deviceLost = false
                    }
                    line.startsWith("== STEP ") && line.contains("starting the Steam client") -> {
                        steamStarted = true
                        inetBlocked = false
                        illegalInstruction = false
                    }
                    steamStarted && (line.contains("socket creation failed: Operation not permitted") ||
                        line.contains("CreatePlatformSocket() failed: Operation not permitted")) ->
                        inetBlocked = true
                    STEAM_EXIT.matches(line) && steamStarted -> {
                        val code = STEAM_EXIT.matchEntire(line)?.groupValues?.get(1)
                        illegalInstruction = code == "132"
                        if (code == "0") inetBlocked = false
                    }
                    line.startsWith("[gamescope]") && line.contains("vulkan:") -> when {
                        line.contains("failed to find physical device") -> missingDevice = true
                        line.contains("selecting physical device") -> missingDevice = false
                        line.contains("(VkResult: -4)") || line.contains("VK_ERROR_DEVICE_LOST") -> deviceLost = true
                    }
                    line.startsWith("MESA: error: kbase: timeout on subqueue") -> deviceLost = true
                }
            }
            return when {
                inetBlocked -> INET_SOCKET_BLOCKED
                illegalInstruction -> STEAM_ILLEGAL_INSTRUCTION
                missingDevice -> VULKAN_DEVICE_MISSING
                deviceLost -> GPU_DEVICE_LOST
                else -> null
            }
        }
    }
}
