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

package com.android.build.gradle.internal.dsl

import com.android.build.api.dsl.Lint
import com.android.build.api.dsl.TargetSdkSpec
import com.android.build.gradle.internal.services.DslServices
import java.io.File
import javax.inject.Inject
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1
import org.gradle.api.Action
import org.gradle.jvm.toolchain.JavaToolchainSpec

/**
 * Backing [Lint] implementation for the deprecated nested `kotlin.android.lint` DSL block.
 *
 * Maintains isolated local [LintImpl] state for scalar and set reads while forwarding mutations to the top-level `lint` extension provided
 * by `com.android.lint` (queuing mutations and replaying them via [applyPendingActions] if `com.android.lint` is applied later). Separate
 * local read state ensures build logic that configures both top-level `lint` and `kotlin.android.lint` during migration does not observe
 * cross-talk on getters, while explicit mutations merge cleanly onto the top-level `lint` extension without clobbering untouched properties
 * or top-level/`settings.lint` set entries.
 *
 * Once `com.android.lint` is applied, [toolchain] delegates directly to the top-level `lint` extension's [JavaToolchainSpec].
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal open class KmpForwardingLint
@Inject
constructor(
  private val dslServices: DslServices,
  private val targetProvider: () -> Lint?,
) : Lint, Lockable {

  private val localLint: LintImpl = dslServices.newDecoratedInstance(LintImpl::class.java, dslServices)
  private val pendingActions = ArrayDeque<(Lint) -> Unit>()
  private val defaultToolchainVendor = localLint.toolchain.vendor.orNull
  private val defaultToolchainImplementation = localLint.toolchain.implementation.orNull
  private val defaultToolchainNativeImageCapable = localLint.toolchain.nativeImageCapable.orNull
  private var localToolchainAccessed = false
  private var localToolchainFlushed = false
  private var locked = false

  override fun lock() {
    locked = true
    (localLint as Lockable).lock()
  }

  private fun checkNotLocked(verb: String, propertyName: String) {
    if (locked) {
      throw AgpDslLockedException(
        "It is too late to $verb $propertyName\n" +
          "It has already been read to configure this project.\n" +
          "Consider either moving this call to be during evaluation,\n" +
          "or using the variant API."
      )
    }
  }

  /**
   * Flushes any pre-plugin [toolchain] changes and queued mutations onto [target] in FIFO order.
   *
   * Owners must invoke this eagerly as soon as `com.android.lint` is applied (for example inside
   * `project.pluginManager.withPlugin(LINT_PLUGIN_ID)`) so queued nested mutations land before any subsequent top-level `lint {}`
   * configuration runs.
   */
  internal fun applyPendingActions(target: Lint) {
    if (localToolchainAccessed && !localToolchainFlushed) {
      val localToolchain = localLint.toolchain
      localToolchain.languageVersion.orNull?.let { target.toolchain.languageVersion.set(it) }
      localToolchain.vendor.orNull
        ?.takeIf { it != defaultToolchainVendor }
        ?.let {
          target.toolchain.vendor.set(it)
        }
      localToolchain.implementation.orNull?.takeIf { it != defaultToolchainImplementation }?.let { target.toolchain.implementation.set(it) }
      localToolchain.nativeImageCapable.orNull
        ?.takeIf { it != defaultToolchainNativeImageCapable }
        ?.let { target.toolchain.nativeImageCapable.set(it) }
      localToolchainFlushed = true
    }
    while (pendingActions.isNotEmpty()) {
      pendingActions.first().invoke(target)
      pendingActions.removeFirst()
    }
  }

  private fun drainedTargetOrNull(): Lint? = targetProvider()?.also { applyPendingActions(it) }

  private fun forward(mutation: (Lint) -> Unit) {
    val target = drainedTargetOrNull()
    if (target != null) {
      mutation(target)
    } else {
      pendingActions.addLast(mutation)
    }
  }

  private fun <T> forwarding(prop: KMutableProperty1<Lint, T>): ReadWriteProperty<KmpForwardingLint, T> =
    object : ReadWriteProperty<KmpForwardingLint, T> {
      override fun getValue(thisRef: KmpForwardingLint, property: KProperty<*>): T = prop.get(localLint)

      override fun setValue(thisRef: KmpForwardingLint, property: KProperty<*>, value: T) {
        checkNotLocked("set", prop.name)
        forward { prop.set(it, value) }
        prop.set(localLint, value)
      }
    }

  /**
   * Isolated set view backed by [localLint] that forwards mutations to the corresponding set on the top-level `lint` extension.
   *
   * Read operations (`size`, `contains`, `iterator`) and mutation return values reflect the local set only. Explicit element removals
   * (`remove`, `removeAll`) forward directly so callers can remove inherited entries by ID, whereas bulk operations (`clear`, `retainAll`,
   * and Groovy `assignAsDelta`) forward only deltas against the local set so `settings.lint` and top-level `lint {}` entries are never
   * wiped.
   */
  private inner class ForwardingMutableSet(private val prop: KProperty1<Lint, MutableSet<String>>) : AbstractMutableSet<String>() {

    private val localSet: MutableSet<String> = prop.get(localLint)

    override val size: Int
      get() = localSet.size

    override fun contains(element: String): Boolean = localSet.contains(element)

    override fun add(element: String): Boolean {
      checkNotLocked("modify", prop.name)
      forward { prop.get(it).add(element) }
      return localSet.add(element)
    }

    override fun addAll(elements: Collection<String>): Boolean {
      checkNotLocked("modify", prop.name)
      val snapshot = elements.toList()
      forward { prop.get(it).addAll(snapshot) }
      return localSet.addAll(snapshot)
    }

    override fun remove(element: String): Boolean {
      checkNotLocked("modify", prop.name)
      forward { prop.get(it).remove(element) }
      return localSet.remove(element)
    }

    override fun removeAll(elements: Collection<String>): Boolean {
      checkNotLocked("modify", prop.name)
      val snapshot = elements.toList()
      forward { prop.get(it).removeAll(snapshot) }
      return localSet.removeAll(snapshot)
    }

    override fun retainAll(elements: Collection<String>): Boolean {
      checkNotLocked("modify", prop.name)
      val retained = elements.toSet()
      val removed = localSet.filterNot { it in retained }
      if (removed.isNotEmpty()) {
        forward { prop.get(it).removeAll(removed) }
      }
      return localSet.retainAll(retained)
    }

    override fun clear() {
      checkNotLocked("modify", prop.name)
      val removed = localSet.toList()
      if (removed.isNotEmpty()) {
        forward { prop.get(it).removeAll(removed) }
      }
      localSet.clear()
    }

    /**
     * Applies a Groovy set setter (`setDisable`, `setCheckOnly`, etc.) as an incremental delta against [localSet] rather than clearing the
     * target set.
     *
     * Unlike [LintImpl]'s `clear() + addAll()`, Groovy `+=` and `-=` desugar to `setX(getX().plus/minus(...))`. Forwarding only removed and
     * newly added items preserves `settings.lint`, top-level `lint {}` entries, and top-level severity overrides.
     */
    fun assignAsDelta(items: Collection<String>) {
      checkNotLocked("modify", prop.name)
      val snapshot = LinkedHashSet(items)
      val removed = localSet.filterNot { it in snapshot }
      val added = snapshot.filterNot { it in localSet }
      if (removed.isNotEmpty() || added.isNotEmpty()) {
        forward { target ->
          val dest = prop.get(target)
          if (removed.isNotEmpty()) dest.removeAll(removed)
          if (added.isNotEmpty()) dest.addAll(added)
        }
      }
      localSet.clear()
      localSet.addAll(snapshot)
    }

    override fun iterator(): MutableIterator<String> {
      val localIterator = localSet.iterator()
      return object : MutableIterator<String> {
        private var lastElement: String? = null

        override fun hasNext(): Boolean = localIterator.hasNext()

        override fun next(): String = localIterator.next().also { lastElement = it }

        override fun remove() {
          checkNotLocked("modify", prop.name)
          val removed = checkNotNull(lastElement) { "next() has not been called before remove()" }
          forward { prop.get(it).remove(removed) }
          localIterator.remove()
          lastElement = null
        }
      }
    }
  }

  private val forwardingDisable = ForwardingMutableSet(Lint::disable)
  override val disable: MutableSet<String>
    get() = forwardingDisable

  fun setDisable(items: Collection<String>) {
    forwardingDisable.assignAsDelta(items)
  }

  fun disable(vararg items: String) {
    disable += items
  }

  private val forwardingEnable = ForwardingMutableSet(Lint::enable)
  override val enable: MutableSet<String>
    get() = forwardingEnable

  fun setEnable(items: Collection<String>) {
    forwardingEnable.assignAsDelta(items)
  }

  fun enable(vararg items: String) {
    enable += items
  }

  private val forwardingCheckOnly = ForwardingMutableSet(Lint::checkOnly)
  override val checkOnly: MutableSet<String>
    get() = forwardingCheckOnly

  fun setCheckOnly(items: Collection<String>) {
    forwardingCheckOnly.assignAsDelta(items)
  }

  fun checkOnly(vararg items: String) {
    checkOnly += items
  }

  override var abortOnError: Boolean by forwarding(Lint::abortOnError)
  override var absolutePaths: Boolean by forwarding(Lint::absolutePaths)
  override var noLines: Boolean by forwarding(Lint::noLines)
  override var quiet: Boolean by forwarding(Lint::quiet)
  override var checkAllWarnings: Boolean by forwarding(Lint::checkAllWarnings)
  override var ignoreWarnings: Boolean by forwarding(Lint::ignoreWarnings)
  override var warningsAsErrors: Boolean by forwarding(Lint::warningsAsErrors)
  override var checkTestSources: Boolean by forwarding(Lint::checkTestSources)
  override var ignoreTestSources: Boolean by forwarding(Lint::ignoreTestSources)
  override var ignoreTestFixturesSources: Boolean by forwarding(Lint::ignoreTestFixturesSources)
  override var checkGeneratedSources: Boolean by forwarding(Lint::checkGeneratedSources)
  override var checkDependencies: Boolean by forwarding(Lint::checkDependencies)
  override var explainIssues: Boolean by forwarding(Lint::explainIssues)
  override var showAll: Boolean by forwarding(Lint::showAll)
  override var checkReleaseBuilds: Boolean by forwarding(Lint::checkReleaseBuilds)
  override var lintConfig: File? by forwarding(Lint::lintConfig)
  override var textReport: Boolean by forwarding(Lint::textReport)
  override var printTextReport: Boolean by forwarding(Lint::printTextReport)
  override var htmlReport: Boolean by forwarding(Lint::htmlReport)
  override var sarifReport: Boolean by forwarding(Lint::sarifReport)
  override var xmlReport: Boolean by forwarding(Lint::xmlReport)
  override var textOutput: File? by forwarding(Lint::textOutput)
  override var htmlOutput: File? by forwarding(Lint::htmlOutput)
  override var xmlOutput: File? by forwarding(Lint::xmlOutput)
  override var sarifOutput: File? by forwarding(Lint::sarifOutput)
  override var baseline: File? by forwarding(Lint::baseline)

  fun setBaseline(baseline: Any) {
    this.baseline = dslServices.file(baseline)
  }

  private val forwardingInformational = ForwardingMutableSet(Lint::informational)
  override val informational: MutableSet<String>
    get() = forwardingInformational

  fun informational(vararg items: String) {
    informational += items
  }

  fun setInformational(items: Collection<String>) {
    forwardingInformational.assignAsDelta(items)
  }

  override val ignore: MutableSet<String>
    get() = disable

  @Deprecated("Replaced by disable")
  fun ignore(vararg items: String) {
    disable(*items)
  }

  @Deprecated("Replaced by setDisable")
  fun setIgnore(items: Collection<String>) {
    setDisable(items)
  }

  private val forwardingWarning = ForwardingMutableSet(Lint::warning)
  override val warning: MutableSet<String>
    get() = forwardingWarning

  fun warning(vararg items: String) {
    warning += items
  }

  fun setWarning(items: Collection<String>) {
    forwardingWarning.assignAsDelta(items)
  }

  private val forwardingError = ForwardingMutableSet(Lint::error)
  override val error: MutableSet<String>
    get() = forwardingError

  fun error(vararg items: String) {
    error += items
  }

  fun setError(items: Collection<String>) {
    forwardingError.assignAsDelta(items)
  }

  private val forwardingFatal = ForwardingMutableSet(Lint::fatal)
  override val fatal: MutableSet<String>
    get() = forwardingFatal

  fun fatal(vararg items: String) {
    fatal += items
  }

  fun setFatal(items: Collection<String>) {
    forwardingFatal.assignAsDelta(items)
  }

  override var targetSdk: Int? by forwarding(Lint::targetSdk)

  // TODO(b/421964815): remove the support for groovy space assignment(e.g `targetSdk 24`).
  @Deprecated("To be removed after Gradle drops space assignment support", ReplaceWith("targetSdk { version = release(value) }"))
  open fun targetSdk(version: Int?) {
    this.targetSdk = version
  }

  override fun targetSdk(action: TargetSdkSpec.() -> Unit) {
    checkNotLocked("set", "targetSdk")
    val spec =
      dslServices.newDecoratedInstance(TargetSdkSpecImpl::class.java, dslServices).also {
        it.version =
          when {
            localLint.targetSdkPreview != null -> it.preview(localLint.targetSdkPreview!!)
            localLint.targetSdk != null -> it.release(localLint.targetSdk!!)
            else -> null
          }
      }
    val initialVersion = spec.version
    action.invoke(spec)
    val updatedVersion = spec.version
    if (updatedVersion == initialVersion) return
    forward { it.targetSdk { version = updatedVersion } }
    localLint.targetSdk { version = updatedVersion }
  }

  open fun targetSdk(action: Action<TargetSdkSpec>) {
    targetSdk { action.execute(this) }
  }

  override var targetSdkPreview: String? by forwarding(Lint::targetSdkPreview)

  /**
   * Returns the top-level `lint` toolchain once `com.android.lint` is applied, or the local toolchain beforehand. References obtained
   * before `com.android.lint` is applied stop forwarding once `com.android.lint` is applied and pending actions are flushed; prefer the
   * top-level `lint {}` block or `toolchain {}`.
   */
  override val toolchain: JavaToolchainSpec
    get() {
      val target = drainedTargetOrNull()
      return if (target != null) {
        target.toolchain
      } else {
        localToolchainAccessed = true
        localLint.toolchain
      }
    }

  override fun toolchain(action: JavaToolchainSpec.() -> Unit) {
    checkNotLocked("modify", "toolchain")
    val target = drainedTargetOrNull()
    if (target != null) {
      target.toolchain(action)
    } else {
      localToolchainAccessed = true
      localLint.toolchain(action)
    }
  }

  open fun toolchain(action: Action<JavaToolchainSpec>) {
    toolchain { action.execute(this) }
  }
}
