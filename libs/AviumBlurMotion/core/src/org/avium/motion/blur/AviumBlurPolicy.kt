/*
 * Copyright (C) 2026 The AviumUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.avium.motion.blur

import android.content.Context
import android.view.WindowManager
import java.lang.reflect.Method
import java.util.function.Consumer

/**
 * Centralized runtime blur capability and accessibility ("Reduce blur effects") policy.
 */
object AviumBlurPolicy {
    private const val PROP_LAUNCHER_BLUR = "persist.avium.launcherblur"

    private val systemPropertiesGetBooleanMethod: Method? by lazy {
        runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            clazz.getMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
        }.getOrNull()
    }

    @JvmStatic
    fun isCrossWindowBlurEnabled(context: Context): Boolean {
        val wm = context.getSystemService(WindowManager::class.java) ?: return false
        return wm.isCrossWindowBlurEnabled
    }

    @JvmStatic
    @JvmOverloads
    fun isLauncherBlurPropertyEnabled(defaultValue: Boolean = true): Boolean {
        val method = systemPropertiesGetBooleanMethod ?: return defaultValue
        return runCatching {
            method.invoke(null, PROP_LAUNCHER_BLUR, defaultValue) as? Boolean ?: defaultValue
        }.getOrDefault(defaultValue)
    }

    @JvmStatic
    @JvmOverloads
    fun isLauncherBlurEffective(context: Context, userPreferenceEnabled: Boolean = true): Boolean {
        return userPreferenceEnabled &&
            isLauncherBlurPropertyEnabled(true) &&
            isCrossWindowBlurEnabled(context)
    }

    @JvmStatic
    fun addCrossWindowBlurListener(context: Context, listener: Consumer<Boolean>): Boolean {
        val wm = context.getSystemService(WindowManager::class.java) ?: return false
        wm.addCrossWindowBlurEnabledListener(listener)
        return true
    }

    @JvmStatic
    fun removeCrossWindowBlurListener(context: Context, listener: Consumer<Boolean>) {
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        wm.removeCrossWindowBlurEnabledListener(listener)
    }
}
