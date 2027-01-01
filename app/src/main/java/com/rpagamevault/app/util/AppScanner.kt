package com.rpagamevault.app.util

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val isGameCategory: Boolean,
    val firstInstallTime: Long,
    val lastUpdateTime: Long
)

object AppScanner {

    private val gamePackageHints = listOf("renpy", "caribdis", "itch", "game")

    fun scanLaunchableUserApps(
        context: Context,
        excludedPackages: Set<String>,
        isCancelled: () -> Boolean = { false }
    ): List<InstalledAppItem> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }

        val seen = LinkedHashSet<String>()
        val results = mutableListOf<InstalledAppItem>()

        for (ri in resolved) {
            if (isCancelled()) return emptyList()
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == selfPkg || pkg in excludedPackages || !seen.add(pkg)) continue

            val pkgInfo = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
            } catch (_: Exception) {
                continue
            }

            val appInfo = pkgInfo.applicationInfo ?: continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

            val pkgLower = pkg.lowercase(Locale.ROOT)
            @Suppress("DEPRECATION")
            val isLegacyGameFlag = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            val isGameByCategory = appInfo.category == ApplicationInfo.CATEGORY_GAME || isLegacyGameFlag
            val isGameByHint = gamePackageHints.any { pkgLower.contains(it) }
            val isGame = isGameByCategory || isGameByHint

            if (isSystem && !isUpdatedSystem && !isGameByCategory) continue

            val label = try {
                appInfo.loadLabel(pm).toString().trim().ifBlank { pkg }
            } catch (_: Exception) {
                pkg
            }

            results.add(
                InstalledAppItem(
                    packageName = pkg,
                    appName = label,
                    isGameCategory = isGame,
                    firstInstallTime = pkgInfo.firstInstallTime,
                    lastUpdateTime = pkgInfo.lastUpdateTime
                )
            )
        }

        return results.sortedWith(
            compareByDescending<InstalledAppItem> { it.isGameCategory }
                .thenByDescending { it.lastUpdateTime }
                .thenBy { it.appName.lowercase(Locale.ROOT) }
        )
    }
}
