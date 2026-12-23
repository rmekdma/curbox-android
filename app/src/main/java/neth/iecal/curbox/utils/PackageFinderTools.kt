package neth.iecal.curbox.utils

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.inputmethod.InputMethodManager


fun getDefaultLauncherPackageName(packageManager: PackageManager): String? {
    val intent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
    }

    val resolveInfo = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
    return resolveInfo?.activityInfo?.packageName
}

/** Every launcher the Home action can open, whether or not the user has chosen a default one. */
fun getHomePackageNames(packageManager: PackageManager): Set<String> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    return packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        // Android Settings registers a fallback Home below zero. It is not a launcher.
        .filter { it.priority >= 0 }
        .mapNotNull { it.activityInfo?.packageName }
        .toSet() + setOfNotNull(getDefaultLauncherPackageName(packageManager))
}


fun getCurrentKeyboardPackageName(context: Context): String? {
    context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    val currentInputMethodId = android.provider.Settings.Secure.getString(
        context.contentResolver,
        android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
    )
    return currentInputMethodId?.substringBefore('/')
}
