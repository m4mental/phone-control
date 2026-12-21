package com.example.phonecontrol

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.RemoteViews
import android.widget.RemoteViewsService

class SpecialFreezerWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        return SpecialFreezerRemoteViewsFactory(this.applicationContext)
    }
}

class SpecialFreezerRemoteViewsFactory(private val context: Context) : RemoteViewsService.RemoteViewsFactory {

    private var specialFrozenAppsList = mutableListOf<String>()

    override fun onCreate() {}

    override fun onDataSetChanged() {
        FreezerManager.pruneUninstalledPackages(context)
        val customSet = FreezerManager.getCustomWidgetApps(context)
        val specialSet = FreezerManager.getSpecialFreezeApps(context)
        val finalSet = if (customSet.isNotEmpty() || specialSet.isNotEmpty()) {
            customSet + specialSet
        } else {
            FreezerManager.getFrozenApps(context)
        }
        val pm = context.packageManager
        val queryFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_DISABLED_COMPONENTS or PackageManager.GET_UNINSTALLED_PACKAGES
        }
        val validApps = finalSet.filter { entry ->
            val (pkg, _) = FreezerManager.parsePackageKey(entry)
            try {
                pm.getApplicationInfo(pkg, queryFlags)
                true
            } catch (_: Exception) {
                false
            }
        }
        specialFrozenAppsList.clear()
        specialFrozenAppsList.addAll(validApps.sorted())
    }

    override fun onDestroy() {
        specialFrozenAppsList.clear()
    }

    override fun getCount(): Int = specialFrozenAppsList.size

    override fun getViewAt(position: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_item_app)
        if (position >= specialFrozenAppsList.size) return views

        val entry = specialFrozenAppsList[position]
        val (pkg, userId) = FreezerManager.parsePackageKey(entry)
        val pm = context.packageManager
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_DISABLED_COMPONENTS or PackageManager.GET_UNINSTALLED_PACKAGES
            }

            var name: String? = null
            var icon: Drawable? = null

            if (userId != 0) {
                try {
                    val userManager = context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
                    val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? android.content.pm.LauncherApps
                    val targetUser = userManager?.userProfiles?.find {
                        Regex("""UserHandle\{(\d+)\}""").find(it.toString())?.groupValues?.getOrNull(1)?.toIntOrNull() == userId
                    }
                    if (targetUser != null && launcherApps != null) {
                        val acts = launcherApps.getActivityList(pkg, targetUser)
                        if (acts.isNotEmpty()) {
                            name = acts[0].label.toString()
                            icon = acts[0].getBadgedIcon(0)
                        }
                    }
                } catch (_: Exception) {}
            }

            if (name == null || icon == null) {
                val appInfo = pm.getApplicationInfo(pkg, flags)
                if (name == null) name = pm.getApplicationLabel(appInfo).toString()
                if (icon == null) icon = pm.getApplicationIcon(appInfo)
            }

            views.setTextViewText(R.id.widget_app_name, name)
            views.setImageViewBitmap(R.id.widget_app_icon, drawableToMonochromeBitmap(icon))

            val fillInIntent = Intent().apply {
                putExtra(SpecialFreezerWidgetProvider.EXTRA_PACKAGE_NAME, entry)
            }
            views.setOnClickFillInIntent(R.id.widget_item_root, fillInIntent)
            views.setOnClickFillInIntent(R.id.widget_app_icon, fillInIntent)
            views.setOnClickFillInIntent(R.id.widget_app_name, fillInIntent)
            views.setViewVisibility(R.id.widget_item_root, android.view.View.VISIBLE)
        } catch (e: Exception) {
            views.setViewVisibility(R.id.widget_item_root, android.view.View.GONE)
        }

        return views
    }

    private fun drawableToMonochromeBitmap(drawable: Drawable): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && drawable is AdaptiveIconDrawable) {
            drawable.monochrome?.let {
                return drawableToBitmap(it, true)
            }
        }
        return drawableToBitmap(drawable, true)
    }

    private fun drawableToBitmap(drawable: Drawable, applyMonochrome: Boolean): Bitmap {
        val size = 108 // Fixed optimal size for 48dp widget icon, lightweight (<46KB) and prevents TransactionTooLargeException
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        
        if (applyMonochrome) {
            val paint = Paint()
            val matrix = ColorMatrix()
            matrix.setSaturation(0f)
            val contrast = 1.2f 
            val brightness = -20f
            val cm = ColorMatrix(floatArrayOf(
                contrast, 0f, 0f, 0f, brightness,
                0f, contrast, 0f, 0f, brightness,
                0f, 0f, contrast, 0f, brightness,
                0f, 0f, 0f, 1f, 0f
            ))
            matrix.postConcat(cm)
            paint.colorFilter = ColorMatrixColorFilter(matrix)
            
            canvas.saveLayer(null, paint)
            drawable.draw(canvas)
            canvas.restore()
        } else {
            drawable.draw(canvas)
        }
        return bitmap
    }

    override fun getLoadingView(): RemoteViews? = null
    override fun getViewTypeCount(): Int = 1
    override fun getItemId(position: Int): Long = position.toLong()
    override fun hasStableIds(): Boolean = true
}
