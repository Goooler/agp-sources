package com.android.build.gradle

import com.android.build.gradle.api.AndroidSourceSet
import com.android.build.gradle.api.ApplicationVariant
import com.android.build.gradle.api.BaseVariant
import com.android.build.gradle.api.BaseVariantOutput
import com.android.build.gradle.internal.CompileOptions
import com.android.build.gradle.internal.coverage.JacocoOptions
import com.android.build.gradle.internal.dependency.SourceSetManager
import com.android.build.gradle.internal.dsl.AaptOptions
import com.android.build.gradle.internal.dsl.AdbOptions
import com.android.build.gradle.internal.dsl.BuildType
import com.android.build.gradle.internal.dsl.DataBindingOptions
import com.android.build.gradle.internal.dsl.DefaultConfig
import com.android.build.gradle.internal.dsl.ExternalNativeBuild
import com.android.build.gradle.internal.dsl.InternalTestExtension
import com.android.build.gradle.internal.dsl.LintOptions
import com.android.build.gradle.internal.dsl.PackagingOptions
import com.android.build.gradle.internal.dsl.ProductFlavor
import com.android.build.gradle.internal.dsl.SigningConfig
import com.android.build.gradle.internal.dsl.Splits
import com.android.build.gradle.internal.dsl.TestExtensionImpl
import com.android.build.gradle.internal.dsl.TestOptions
import com.android.build.gradle.internal.dsl.ViewBindingOptionsImpl
import com.android.build.gradle.internal.errors.DeprecationReporter
import com.android.build.gradle.internal.services.DslServices
import com.android.build.gradle.internal.tasks.factory.BootClasspathConfig
import com.android.builder.core.LibraryRequest
import com.android.repository.Revision
import com.google.wireless.android.sdk.stats.GradleBuildProject
import javax.inject.Inject
import org.gradle.api.DomainObjectSet
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.internal.DefaultDomainObjectSet
import org.gradle.api.plugins.ExtensionContainer

/**
 * An intermediate implementation class of the previous `android` extension for the `com.android.test` plugin
 *
 * Replaced by [com.android.build.api.dsl.TestExtension] .
 */
@Deprecated(
  message =
    "Replaced by com.android.build.api.dsl.TestExtension.\n" +
      "This class is not used for the public extensions in AGP  when android.newDsl=true, which is the default in AGP 9.0, and will be removed in AGP 10.0.",
  replaceWith = ReplaceWith("com.android.build.api.dsl.TestExtension"),
)
abstract class TestExtension
@Inject
constructor(
  dslServices: DslServices,
  bootClasspathConfig: BootClasspathConfig,
  buildOutputs: NamedDomainObjectContainer<BaseVariantOutput>,
  sourceSetManager: SourceSetManager,
  private val publicExtensionImpl: TestExtensionImpl,
  stats: GradleBuildProject.Builder?,
) :
  BaseExtension(dslServices, bootClasspathConfig, buildOutputs, sourceSetManager, false, stats),
  TestAndroidConfig,
  InternalTestExtension by publicExtensionImpl {

  // Manual override to avoid the kotlin delegation
  // from interfering with Gradle's ExtensionAware mechanism
  abstract override fun getExtensions(): ExtensionContainer

  // Overrides to make the parameterized types match, due to BaseExtension being part of
  // the previous public API and not wanting to paramerterize that.
  override val buildTypes: NamedDomainObjectContainer<BuildType>
    get() = publicExtensionImpl.buildTypes as NamedDomainObjectContainer<BuildType>

  override val defaultConfig: DefaultConfig
    get() = publicExtensionImpl.defaultConfig as DefaultConfig

  override val productFlavors: NamedDomainObjectContainer<ProductFlavor>
    get() = publicExtensionImpl.productFlavors as NamedDomainObjectContainer<ProductFlavor>

  override val sourceSets: NamedDomainObjectContainer<AndroidSourceSet>
    get() = publicExtensionImpl.sourceSets

  override val packagingOptions: PackagingOptions
    get() = publicExtensionImpl.packagingOptions

  override val signingConfigs: NamedDomainObjectContainer<SigningConfig>
    get() = publicExtensionImpl.signingConfigs

  override val externalNativeBuild: ExternalNativeBuild
    get() = publicExtensionImpl.externalNativeBuild as ExternalNativeBuild

  override val aaptOptions: AaptOptions
    get() = publicExtensionImpl.aaptOptions

  override val adbOptions: AdbOptions
    get() = publicExtensionImpl.adbOptions

  override val dataBinding: DataBindingOptions
    get() = publicExtensionImpl.dataBinding

  override val viewBinding: ViewBindingOptionsImpl
    get() = publicExtensionImpl.viewBinding

  override val jacoco: JacocoOptions
    get() = publicExtensionImpl.jacoco

  override val testOptions: TestOptions
    get() = publicExtensionImpl.testOptions

  override val splits: Splits
    get() = publicExtensionImpl.splits as Splits

  override val lintOptions: LintOptions
    get() = publicExtensionImpl.lintOptions

  override val compileOptions: CompileOptions
    get() = publicExtensionImpl.compileOptions as CompileOptions

  private val applicationVariantList: DomainObjectSet<ApplicationVariant> = dslServices.domainObjectSet(ApplicationVariant::class.java)

  /**
   * The list of Application variants. Since the collections is built after evaluation, it should be used with Gradle's `all` iterator to
   * process future items.
   */
  val applicationVariants: DefaultDomainObjectSet<ApplicationVariant>
    get() {
      dslServices.deprecationReporter.reportDeprecatedApi( // TODO(b/482133164): Investigate using StackWalker for better blame attribution.
        newApiElement = "AndroidComponentsExtension",
        oldApiElement = "applicationVariants",
        url = "http://developer.android.com/build/r/new-dsl",
        deprecationTarget = DeprecationReporter.DeprecationTarget.LEGACY_VARIANT_API,
      )
      recordOldVariantApiUsage()
      return applicationVariantList as DefaultDomainObjectSet<ApplicationVariant>
    }

  override fun addVariant(variant: BaseVariant) {
    if (dslServices.projectOptions.useNewDsl(dslServices.projectInfo.path)) return
    applicationVariantList.add(variant as ApplicationVariant)
  }

  open fun targetProjectPath(targetProjectPath: String?) {
    checkWritability()
    publicExtensionImpl.targetProjectPath = targetProjectPath
  }

  /**
   * The variant of the tested project.
   *
   * Default is 'debug'
   *
   * @deprecated This is deprecated, test module can now test all flavors.
   */
  override var targetVariant: String
    get() = ""
    set(value) = targetVariant(value)

  open fun targetVariant(targetVariant: String) {
    checkWritability()
    System.err.println("android.targetVariant is deprecated, all variants are now tested.")
  }

  override val flavorDimensionList: MutableList<String>
    get() = flavorDimensions

  override val buildToolsRevision: Revision
    get() = Revision.parseRevision(buildToolsVersion, Revision.Precision.MICRO)

  override val libraryRequests: MutableCollection<LibraryRequest>
    get() = publicExtensionImpl.libraryRequests

  override val testBuildType: String?
    get() = null

  // TODO(b/421964815): remove the support for groovy space assignment(e.g `compileSdk 24`).
  @Deprecated("To be removed after Gradle drops space assignment support", ReplaceWith("compileSdk {}"))
  open fun compileSdk(version: Int) {
    compileSdk = version
  }
}
