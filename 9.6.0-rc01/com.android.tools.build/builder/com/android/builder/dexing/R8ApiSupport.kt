/*
 * Copyright (C) 2026 The Android Open Source Project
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

@file:JvmName("R8ApiSupport")

package com.android.builder.dexing

import com.android.tools.r8.Version
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

private val r8Logger: Logger = Logger.getLogger("R8")
private val warnedFeatures = ConcurrentHashMap.newKeySet<String>()

/**
 * Runs [block] and ignores [NoSuchMethodError], or [NoClassDefFoundError] for R8 classes, logging a warning once per feature when [feature]
 * is unsupported at runtime.
 */
fun runIfR8ApiSupported(feature: String, block: Runnable): Boolean {
  try {
    block.run()
    return true
  } catch (_: NoSuchMethodError) {} catch (e: NoClassDefFoundError) {
    if (e.message?.replace('.', '/')?.contains("com/android/tools/r8/") != true) throw e
  }
  if (warnedFeatures.add(feature)) {
    r8Logger.warning("R8 ${Version.getVersionString().substringBefore(' ')} does not support $feature; ignoring")
  }
  return false
}
