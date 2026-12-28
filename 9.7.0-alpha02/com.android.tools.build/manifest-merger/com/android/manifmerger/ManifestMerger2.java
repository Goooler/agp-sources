/*
 * Copyright (C) 2014 The Android Open Source Project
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

package com.android.manifmerger;

import static com.android.SdkConstants.ATTR_NAME;
import static com.android.SdkConstants.ATTR_SPLIT;
import static com.android.manifmerger.ManifestModel.NodeTypes.MODULE;
import static com.android.manifmerger.ManifestModel.NodeTypes.USES_SDK;
import static com.android.manifmerger.MergingReport.MergedManifestKind.AAPT_SAFE;
import static com.android.manifmerger.PlaceholderHandler.APPLICATION_ID;
import static com.android.manifmerger.PlaceholderHandler.KeyBasedValueResolver;
import static com.android.manifmerger.PlaceholderHandler.PACKAGE_NAME;

import com.android.AndroidXConstants;
import com.android.SdkConstants;
import com.android.annotations.concurrency.Immutable;
import com.android.ide.common.blame.SourceFile;
import com.android.ide.common.blame.SourceFilePosition;
import com.android.ide.common.blame.SourcePosition;
import com.android.utils.FileUtils;
import com.android.utils.ILogger;
import com.android.utils.Pair;
import com.android.utils.PositionXmlParser;
import com.android.utils.XmlUtils;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Multimap;
import com.google.common.collect.Sets;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.xml.parsers.ParserConfigurationException;

/** merges android manifest files, idempotent. */
@Immutable
public class ManifestMerger2 {

    public static final String COMPATIBLE_SCREENS_SUB_MANIFEST = "Compatible-Screens sub-manifest";

    private static final String SPLIT_IN_DYNAMIC_FEATURE =
            "https://d.android.com/r/studio-ui/dynamic-delivery/dynamic-feature-manifest";

    @NotNull
    private final File mManifestFile;

    @NotNull
    private final Map<String, Object> mPlaceHolderValues;

    @NotNull
    private final KeyBasedValueResolver<ManifestSystemProperty>
            mSystemPropertyResolver;

    @NotNull
    private final ILogger mLogger;
    @NotNull
    private final ImmutableList<Pair<String, File>> mLibraryFiles;
    @NotNull
    private final ImmutableList<File> mFlavorsAndBuildTypeFiles;
    @NotNull
    private final ImmutableList<Invoker.Feature> mOptionalFeatures;
    @NotNull
    private final MergeType mMergeType;
    @NotNull
    private final XmlDocument.Type mDocumentType;
    @NotNull
    private final Optional<File> mReportFile;
    @NotNull private final String mFeatureName;
    @Nullable private final String mNamespace;
    @NotNull private final FileStreamProvider mFileStreamProvider;
    @Nullable private final ManifestDocumentProvider mManifestDocumentProvider;
    @NotNull private final ProcessCancellationChecker mProcessCancellationChecker;
    @NotNull private final ImmutableList<File> mNavigationFiles;
    @NotNull private final ImmutableList<File> mNavigationJsons;
    @NotNull private final DocumentModel<ManifestModel.NodeTypes> mModel;
    @NotNull private final ImmutableList<String> mDependencyFeatureNames;
    @NotNull private final ImmutableList<String> mAllowedNonUniqueNamespaces;
    @Nullable private final String mGeneratedLocaleConfigAttribute;

    private ManifestMerger2(
            @NotNull ILogger logger,
            @NotNull File mainManifestFile,
            @NotNull ImmutableList<Pair<String, File>> libraryFiles,
            @NotNull ImmutableList<File> flavorsAndBuildTypeFiles,
            @NotNull ImmutableList<Invoker.Feature> optionalFeatures,
            @NotNull Map<String, Object> placeHolderValues,
            @NotNull KeyBasedValueResolver<ManifestSystemProperty> systemPropertiesResolver,
            @NotNull MergeType mergeType,
            @NotNull XmlDocument.Type documentType,
            @NotNull Optional<File> reportFile,
            @NotNull String featureName,
            @Nullable String namespace,
            @NotNull FileStreamProvider fileStreamProvider,
            @Nullable ManifestDocumentProvider manifestDocumentProvider,
            @NotNull ProcessCancellationChecker processCancellationChecker,
            @NotNull ImmutableList<File> navigationFiles,
            @NotNull ImmutableList<File> navigationJsons,
            @NotNull ImmutableList<String> dependencyFeatureNames,
            @NotNull ImmutableList<String> allowedNonUniqueNamespaces,
            @Nullable String generatedLocaleConfigAttribute) {
        this.mSystemPropertyResolver = systemPropertiesResolver;
        this.mPlaceHolderValues = placeHolderValues;
        this.mManifestFile = mainManifestFile;
        this.mLogger = logger;
        this.mLibraryFiles = libraryFiles;
        this.mFlavorsAndBuildTypeFiles = flavorsAndBuildTypeFiles;
        this.mOptionalFeatures = optionalFeatures;
        this.mMergeType = mergeType;
        this.mDocumentType = documentType;
        this.mReportFile = reportFile;
        this.mFeatureName = featureName;
        this.mNamespace = namespace;
        this.mFileStreamProvider = fileStreamProvider;
        this.mManifestDocumentProvider = manifestDocumentProvider;
        this.mProcessCancellationChecker = processCancellationChecker;
        this.mNavigationFiles = navigationFiles;
        this.mNavigationJsons = navigationJsons;
        this.mDependencyFeatureNames = dependencyFeatureNames;
        this.mModel =
                new ManifestModel(
                        mOptionalFeatures.contains(
                                Invoker.Feature.HANDLE_VALUE_CONFLICTS_AUTOMATICALLY));
        this.mAllowedNonUniqueNamespaces = allowedNonUniqueNamespaces;
        this.mGeneratedLocaleConfigAttribute = generatedLocaleConfigAttribute;
    }

    /**
     * Perform high level ordering of files merging and delegates actual merging to {@link
     * XmlDocument#merge}
     *
     * @return the merging activity report.
     * @throws MergeFailureException if the merging cannot be completed (for instance, if xml files
     *     cannot be loaded).
     */
    @NotNull
    private MergingReport merge() throws MergeFailureException {
        // initiate a new merging report
        MergingReport.Builder mergingReportBuilder = new MergingReport.Builder(mLogger);

        SelectorResolver selectors = new SelectorResolver();

        LoadedManifestInfo loadedMainManifestInfo =
                loadMainManifest(selectors, mergingReportBuilder);
        if (loadedMainManifestInfo == null) {
            return mergingReportBuilder.build();
        }

        Optional<XmlAttribute> mainPackageAttribute =
                loadedMainManifestInfo.getXmlDocument().getPackage();
        final String originalMainManifestPackageName =
                mainPackageAttribute.map(XmlAttribute::getValue).orElse(null);

        checkMainManifestPackage(loadedMainManifestInfo, originalMainManifestPackageName);

        warnIfInstantApp(loadedMainManifestInfo);

        mProcessCancellationChecker.check();

        // load all the libraries xml files early to have a list of all possible node:selector
        // values.
        List<LoadedManifestInfo> loadedLibraryDocuments =
                loadLibraries(selectors, mergingReportBuilder, originalMainManifestPackageName);

        checkNamespaceUniqueness(
                loadedMainManifestInfo, loadedLibraryDocuments, mergingReportBuilder);

        PhaseResult overlays =
                mergeOverlays(
                        selectors,
                        loadedMainManifestInfo,
                        mainPackageAttribute,
                        mergingReportBuilder);
        if (overlays.stop) {
            return mergingReportBuilder.build();
        }

        PhaseResult merged =
                mergeMainAndLibraries(
                        overlays.document,
                        loadedMainManifestInfo,
                        loadedLibraryDocuments,
                        mergingReportBuilder);
        if (merged.stop) {
            return mergingReportBuilder.build();
        }

        PhaseResult processed =
                postProcessMergedDocument(
                        merged.document, originalMainManifestPackageName, mergingReportBuilder);
        if (processed.stop) {
            return mergingReportBuilder.build();
        }

        XmlDocument finalMergedDocument = processed.document;

        if (checkApplicationPackageName(
                finalMergedDocument, loadedMainManifestInfo, mergingReportBuilder)) {
            return mergingReportBuilder.build();
        }

        validateAndCleanUp(finalMergedDocument, mergingReportBuilder);

        // extract fully qualified class names before handling other optional features.
        if (mOptionalFeatures.contains(Invoker.Feature.EXTRACT_FQCNS)) {
            extractFqcns(
                    resolveFqcnNamespace(originalMainManifestPackageName),
                    finalMergedDocument.getRootNode());
        }

        mProcessCancellationChecker.check();

        // handle optional features which don't need access to XmlDocument layer.
        processOptionalFeatures(finalMergedDocument, mergingReportBuilder);

        // android:exported should have an explicit value for S and above with <intent-filter>,
        // output an error message to the user if android:exported is not explicitly specified
        checkExportedDeclaration(finalMergedDocument, mergingReportBuilder);

        if (shouldStopAfterErrors(mergingReportBuilder)) {
            return mergingReportBuilder.build();
        }

        setMergedOutputs(finalMergedDocument, mergingReportBuilder);

        MergingReport mergingReport = mergingReportBuilder.build();

        if (mReportFile.isPresent()) {
            writeReport(mergingReport);
        }

        return mergingReport;
    }

    /**
     * Returns true if errors have been reported and {@link
     * Invoker.Feature#KEEP_GOING_AFTER_ERRORS} is not set.
     */
    private boolean shouldStopAfterErrors(@NotNull MergingReport.Builder mergingReportBuilder) {
        return mergingReportBuilder.hasErrors()
                && !mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS);
    }

    /**
     * Loads the main manifest and runs its top-level checks. Returns null if merging should stop.
     */
    @Nullable
    private LoadedManifestInfo loadMainManifest(
            @NotNull SelectorResolver selectors,
            @NotNull MergingReport.Builder mergingReportBuilder)
            throws MergeFailureException {
        // load the main manifest file to do some checking along the way.
        LoadedManifestInfo loadedMainManifestInfo =
                load(
                        new ManifestInfo(mManifestFile.getName(), mManifestFile, mDocumentType),
                        selectors,
                        mergingReportBuilder,
                        mNamespace,
                        null /* mainManifestInfo */);

        mProcessCancellationChecker.check();

        // perform all top-level verifications.
        if (!loadedMainManifestInfo
                        .getXmlDocument()
                        .checkTopLevelDeclarations(
                                mPlaceHolderValues,
                                mergingReportBuilder,
                                mDocumentType,
                                mOptionalFeatures.contains(
                                        Invoker.Feature.USES_SDK_IN_MANIFEST_LENIENT_HANDLING))
                && !mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)) {
            return null;
        }

        if (!mFeatureName.isEmpty()) {
            if (!Invoker.FEATURE_NAME_PATTERN.matcher(mFeatureName).matches()) {
                mergingReportBuilder.addMessage(
                        new SourceFile(mManifestFile),
                        MergingReport.Record.Severity.ERROR,
                        "FeatureName must follow "
                                + Invoker.FEATURE_NAME_PATTERN.pattern()
                                + " regex, found "
                                + mFeatureName);
            }
            loadedMainManifestInfo =
                    removeDynamicFeatureManifestSplitAttributeIfSpecified(
                            loadedMainManifestInfo, mergingReportBuilder);
        }
        return loadedMainManifestInfo;
    }

    /**
     * Merges the flavor and build type overlays, in priority order, ahead of the main manifest.
     */
    @NotNull
    private PhaseResult mergeOverlays(
            @NotNull SelectorResolver selectors,
            @NotNull LoadedManifestInfo loadedMainManifestInfo,
            @NotNull Optional<XmlAttribute> mainPackageAttribute,
            @NotNull MergingReport.Builder mergingReportBuilder)
            throws MergeFailureException {
        // invariant : xmlDocumentOptional holds the higher priority document and we try to
        // merge in lower priority documents.
        @Nullable XmlDocument xmlDocumentOptional = null;
        for (File inputFile : mFlavorsAndBuildTypeFiles) {
            mProcessCancellationChecker.check();
            mLogger.verbose("Merging flavors and build manifest %s \n", inputFile.getPath());
            LoadedManifestInfo overlayDocument;
            try {
                overlayDocument =
                        load(
                                new ManifestInfo(null, inputFile, XmlDocument.Type.OVERLAY),
                                selectors,
                                mergingReportBuilder,
                                mNamespace,
                                loadedMainManifestInfo);
            } catch (MergeFailureException e) {
                if (mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)
                        && isXmlLoadException(e.getCause())) {
                    recordXmlParseError(
                            mergingReportBuilder, new SourceFile(inputFile), e.getCause());
                    continue;
                }
                throw e;
            }

            if (!mFeatureName.isEmpty()) {
                overlayDocument =
                        removeDynamicFeatureManifestSplitAttributeIfSpecified(
                                overlayDocument, mergingReportBuilder);
            }

            // check package declaration.
            Optional<XmlAttribute> packageAttribute =
                    overlayDocument.getXmlDocument().getPackage();
            // if overlay file declares a package name, it should be the same as the namespace
            if (!Strings.isNullOrEmpty(loadedMainManifestInfo.getNamespace())
                    && packageAttribute.isPresent()
                    && !loadedMainManifestInfo
                            .getNamespace()
                            .equals(packageAttribute.get().getValue())) {
                // no suggestion for library since this is actually forbidden to change the
                // the package name per flavor.
                String message =
                        mMergeType == MergeType.APPLICATION
                                ? String.format(
                                        "Overlay manifest:package attribute declared at %1$s"
                                            + " value=(%2$s)\n"
                                            + "\tdoes not match the module's namespace (%3$s).\n"
                                            + "\tSuggestion: remove the package=\"%2$s\""
                                            + " declaration at %4$s.\n"
                                            + "\tIf you want to customize the applicationId for a"
                                            + " buildType or productFlavor, consider setting"
                                            + " applicationIdSuffix or using the Variant API.\n"
                                            + "\tFor more information, see "
                                            + "https://developer.android.com/studio/build/build-variants",
                                        packageAttribute.get().printPosition(),
                                        packageAttribute.get().getValue(),
                                        loadedMainManifestInfo.getNamespace(),
                                        packageAttribute.get().getSourceFile().print(false))
                                : String.format(
                                        "Overlay manifest:package attribute declared at %1$s"
                                            + " value=(%2$s)\n"
                                            + "\tdoes not match the module's namespace (%3$s).\n"
                                            + "\tSuggestion: remove the package=\"%2$s\""
                                            + " declaration at %4$s.",
                                        packageAttribute.get().printPosition(),
                                        packageAttribute.get().getValue(),
                                        loadedMainManifestInfo.getNamespace(),
                                        packageAttribute.get().getSourceFile().print(false));
                mergingReportBuilder.addMessage(
                        overlayDocument.getXmlDocument().getSourceFile(),
                        MergingReport.Record.Severity.ERROR,
                        message);
                if (!mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)) {
                    return PhaseResult.STOP;
                }
            }

            if (mainPackageAttribute.isPresent()) {
                overlayDocument
                        .getXmlDocument()
                        .getRootNode()
                        .setAttribute("package", mainPackageAttribute.get().getValue());
                overlayDocument.getXmlDocument().resetRootNode();
            }
            Optional<XmlDocument> newMergedDocument =
                    merge(xmlDocumentOptional, overlayDocument, mergingReportBuilder);

            xmlDocumentOptional = newMergedDocument.orElse(null);

            if (!newMergedDocument.isPresent()
                    && !mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)) {
                return PhaseResult.STOP;
            }
        }
        return PhaseResult.continueWith(xmlDocumentOptional);
    }

    /**
     * Merges the main manifest into the merged overlays, injects system properties, and then
     * merges each library manifest.
     */
    @NotNull
    private PhaseResult mergeMainAndLibraries(
            @Nullable XmlDocument xmlDocumentOptional,
            @NotNull LoadedManifestInfo loadedMainManifestInfo,
            @NotNull List<LoadedManifestInfo> loadedLibraryDocuments,
            @NotNull MergingReport.Builder mergingReportBuilder) {
        mProcessCancellationChecker.check();

        mLogger.verbose("Merging main manifest %s\n", mManifestFile.getPath());
        Optional<XmlDocument> newMergedDocument =
                merge(xmlDocumentOptional, loadedMainManifestInfo, mergingReportBuilder);

        if (!newMergedDocument.isPresent()
                && !mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)) {
            return PhaseResult.STOP;
        }
        xmlDocumentOptional = newMergedDocument.get();

        // Capture main's declared package before system property injection so MergeType.LIBRARY
        // with overlays still restores it even if KEEP_GOING_AFTER_ERRORS skipped all overlays
        // and xmlDocumentOptional aliases loadedMainManifestInfo.
        String mainManifestPackageBeforeInjection =
                mMergeType == MergeType.LIBRARY && !mFlavorsAndBuildTypeFiles.isEmpty()
                        ? loadedMainManifestInfo
                                .getXmlDocument()
                                .getRootNode()
                                .getXml()
                                .getAttribute("package")
                        : null;

        // perform system property injection
        performSystemPropertiesInjection(mergingReportBuilder, xmlDocumentOptional);

        // force main manifest package into resulting merged file when creating a library manifest.
        if (mMergeType == MergeType.LIBRARY) {
            // extract the package name...
            String mainManifestPackageName =
                    mainManifestPackageBeforeInjection != null
                            ? mainManifestPackageBeforeInjection
                            : loadedMainManifestInfo
                                    .getXmlDocument()
                                    .getRootNode()
                                    .getXml()
                                    .getAttribute("package");
            // save it in the selector instance.
            if (!Strings.isNullOrEmpty(mainManifestPackageName)) {
                xmlDocumentOptional
                        .getRootNode()
                        .setAttribute("package", mainManifestPackageName);
            }
        }
        for (LoadedManifestInfo libraryDocument : loadedLibraryDocuments) {
            mLogger.verbose("Merging library manifest " + libraryDocument.getLocation());
            if (!mOptionalFeatures.contains(Invoker.Feature.ALLOW_INSTRUMENTATION_FROM_LIBRARIES)) {
                ignoreLibraryInstrumentationElements(libraryDocument, mergingReportBuilder);
            }
            newMergedDocument = merge(xmlDocumentOptional, libraryDocument, mergingReportBuilder);
            if (!newMergedDocument.isPresent()
                    && !mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)) {
                return PhaseResult.STOP;
            }
            xmlDocumentOptional = newMergedDocument.get();

            mProcessCancellationChecker.check();
        }
        return PhaseResult.continueWith(xmlDocumentOptional);
    }

    /**
     * Expands navigation graphs, trims elements, performs the final placeholder substitution, and
     * strips the target SDK from library manifests.
     */
    @NotNull
    private PhaseResult postProcessMergedDocument(
            @NotNull XmlDocument xmlDocumentOptional,
            @Nullable String originalMainManifestPackageName,
            @NotNull MergingReport.Builder mergingReportBuilder)
            throws MergeFailureException {
        // done with proper merging phase, now we need to expand <nav-graph> elements, trim unwanted
        // elements, perform placeholder substitution and system properties injection.

        if (mMergeType == MergeType.APPLICATION) {
            xmlDocumentOptional = expandNavigationGraphs(xmlDocumentOptional, mergingReportBuilder);
        }

        if (shouldStopAfterErrors(mergingReportBuilder)) {
            return PhaseResult.STOP;
        }

        ElementsTrimmer.trim(xmlDocumentOptional, mergingReportBuilder);
        if (shouldStopAfterErrors(mergingReportBuilder)) {
            return PhaseResult.STOP;
        }

        if (!mOptionalFeatures.contains(Invoker.Feature.NO_PLACEHOLDER_REPLACEMENT)) {
            // do one last placeholder substitution, this is useful as we don't stop the build
            // when a library failed a placeholder substitution, but the element might have
            // been overridden so the problem was transient. However, with the final document
            // ready, all placeholders values must have been provided.
            MergingReport.Record.Severity severity =
                    !mMergeType.isFullPlaceholderSubstitutionRequired()
                            ? MergingReport.Record.Severity.INFO
                            : MergingReport.Record.Severity.ERROR;
            performPlaceHolderSubstitution(
                    xmlDocumentOptional,
                    originalMainManifestPackageName,
                    mergingReportBuilder,
                    severity);
            if (shouldStopAfterErrors(mergingReportBuilder)) {
                return PhaseResult.STOP;
            }
        }

        mProcessCancellationChecker.check();

        // if it's a library of any kind - need to remove targetSdk
        if (!mOptionalFeatures.contains(Invoker.Feature.DISABLE_STRIP_LIBRARY_TARGET_SDK)
                && mMergeType != MergeType.APPLICATION) {
            stripTargetSdk(xmlDocumentOptional);
        }
        return PhaseResult.continueWith(xmlDocumentOptional);
    }

    /**
     * Reports an error if an application package name has no dot. Returns true if merging should
     * stop.
     */
    private boolean checkApplicationPackageName(
            @NotNull XmlDocument finalMergedDocument,
            @NotNull LoadedManifestInfo loadedMainManifestInfo,
            @NotNull MergingReport.Builder mergingReportBuilder) {
        Optional<XmlAttribute> packageAttr = finalMergedDocument.getPackage();
        // We allow single word package name for library and fused libraries, the platform does
        // not allow for single word application package names.
        if (mMergeType == MergeType.APPLICATION && packageAttr.isPresent()) {
            XmlAttribute packageNameAttribute = packageAttr.get();
            String packageName = packageNameAttribute.getValue();
            // We accept absence of dot only if NO_PLACEHOLDER_REPLACEMENT is true and packageName
            // is a placeholder
            if (!(mOptionalFeatures.contains(Invoker.Feature.NO_PLACEHOLDER_REPLACEMENT)
                            && PlaceholderHandler.isPlaceHolder(packageName))
                    && !packageName.contains(".")) {
                mergingReportBuilder.addMessage(
                        loadedMainManifestInfo.getXmlDocument().getSourceFile(),
                        MergingReport.Record.Severity.ERROR,
                        String.format(
                                "Package name '%1$s' at position %2$s should contain at "
                                        + "least one '.' (dot) character",
                                packageName, packageNameAttribute.printPosition()));
                if (!mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Restores tools namespace and node operations, runs post-merge validation, and removes the
     * android namespace prefix from element names.
     */
    private void validateAndCleanUp(
            @NotNull XmlDocument finalMergedDocument,
            @NotNull MergingReport.Builder mergingReportBuilder) {
        // This will be removed again later when using Invoker.Feature.REMOVE_TOOLS_DECLARATIONS
        // As long as it is not used by tools:requiredByPrivacySandboxSdk.
        PostValidator.enforceToolsNamespaceDeclaration(finalMergedDocument);

        mProcessCancellationChecker.check();

        // reset the node operations to their original ones if they get changed
        finalMergedDocument.originalNodeOperation.forEach(
                (k, v) -> {
                    k.setAttributeNS(SdkConstants.TOOLS_URI, "tools:node", v.toXmlName());
                });

        PostValidator.validate(finalMergedDocument, mergingReportBuilder, mOptionalFeatures);
        if (shouldStopAfterErrors(mergingReportBuilder)) {
            mergingReportBuilder.addMessage(
                    finalMergedDocument.getRootNode(),
                    MergingReport.Record.Severity.WARNING,
                    "Post merge validation failed");
        }

        finalMergedDocument.clearNodeNamespaces();
    }

    /**
     * Warns, or fails, when the main manifest declares a {@code package} attribute while {@link
     * Invoker.Feature#CHECK_IF_PACKAGE_IN_MAIN_MANIFEST} is set.
     */
    private void checkMainManifestPackage(
            @NotNull LoadedManifestInfo loadedMainManifestInfo,
            @Nullable String originalMainManifestPackageName) {
        if (mOptionalFeatures.contains(Invoker.Feature.CHECK_IF_PACKAGE_IN_MAIN_MANIFEST)
                && originalMainManifestPackageName != null) {
            if (originalMainManifestPackageName.equals(mNamespace)) {
                if (!mOptionalFeatures.contains(
                        Invoker.Feature.SUPPRESS_MANIFEST_PACKAGE_WARNING)) {
                    String message =
                            String.format(
                                    "package=\"%1$s\" found in source AndroidManifest.xml: %2$s.\n"
                                        + "Setting the namespace via the package attribute in the"
                                        + " source AndroidManifest.xml is no longer supported, and"
                                        + " the value is ignored.\n"
                                        + "Recommendation: remove package=\"%1$s\" from the source"
                                        + " AndroidManifest.xml: %2$s.",
                                    originalMainManifestPackageName,
                                    loadedMainManifestInfo.getLocation().getAbsolutePath());
                    mLogger.warning(message);
                }
            } else {
                String message =
                        String.format(
                                "Incorrect package=\"%1$s\" found in source AndroidManifest.xml: "
                                        + "%2$s.\n"
                                        + "Setting the namespace via the package attribute in the "
                                        + "source AndroidManifest.xml is no longer supported.\n"
                                        + "Recommendation: remove package=\"%1$s\" from the source "
                                        + "AndroidManifest.xml: %2$s.",
                                originalMainManifestPackageName,
                                loadedMainManifestInfo.getLocation().getAbsolutePath());
                mLogger.error(null, message);
                throw new RuntimeException(message);
            }
        }
    }

    /**
     * Logs a deprecation warning when {@link Invoker.Feature#CHECK_INSTANT_FLAG} is set and the
     * main manifest declares an instant app module.
     */
    private void warnIfInstantApp(@NotNull LoadedManifestInfo loadedMainManifestInfo) {
        Optional<XmlElement> module =
                loadedMainManifestInfo.getXmlDocument().getRootNode().getFirstNodeByType(MODULE);
        final String instantFlag =
                module.flatMap(
                                element ->
                                        element.getAttribute(
                                                XmlNode.fromNSName(
                                                        "http://schemas.android.com/apk/distribution",
                                                        "dist",
                                                        "instant")))
                        .map(XmlAttribute::getValue)
                        .orElse(null);

        if (mOptionalFeatures.contains(Invoker.Feature.CHECK_INSTANT_FLAG)
                && "true".equals(instantFlag)) {
            String message =
                    String.format(
                            "Module with AndroidManifest.xml (%1$s) is declared as Instant App. \n"
                                + "Instant Apps support will be removed by Google Play in December"
                                + " 2025. \n"
                                + "Publishing and all Google Play Instant APIs will no longer work."
                                + " Tooling support will be removed in Android Studio Otter Feature"
                                + " Drop.\n",
                            loadedMainManifestInfo.getLocation().getAbsolutePath());
            mLogger.warning(message);
        }
    }

    /** Checks that each module and library has a unique namespace, unless the check is disabled. */
    private void checkNamespaceUniqueness(
            @NotNull LoadedManifestInfo loadedMainManifestInfo,
            @NotNull List<LoadedManifestInfo> loadedLibraryDocuments,
            @NotNull MergingReport.Builder mergingReportBuilder) {
        // make sure each module/library has a unique namespace
        boolean enforceUniquePackageName =
                mOptionalFeatures.contains(Invoker.Feature.ENFORCE_UNIQUE_PACKAGE_NAME);
        boolean disablePackageUniquenessCheck =
                mOptionalFeatures.contains(Invoker.Feature.DISABLE_PACKAGE_NAME_UNIQUENESS_CHECK);
        if (enforceUniquePackageName && disablePackageUniquenessCheck) {
            mLogger.warning(
                    "Both flags ENFORCE_UNIQUE_PACKAGE_NAME and"
                            + " DISABLE_PACKAGE_NAME_UNIQUENESS_CHECK are found to be true."
                            + " Flag ENFORCE_UNIQUE_PACKAGE_NAME will be ignored because package"
                            + " name uniqueness check is disabled.");
        }
        if (!disablePackageUniquenessCheck) {
            checkUniqueNamespaces(
                    loadedMainManifestInfo,
                    loadedLibraryDocuments,
                    mAllowedNonUniqueNamespaces,
                    mergingReportBuilder,
                    enforceUniquePackageName);
        }
    }

    /** Replaces {@code <nav-graph>} elements with the intent filters they declare. */
    @NotNull
    private XmlDocument expandNavigationGraphs(
            @NotNull XmlDocument xmlDocument, @NotNull MergingReport.Builder mergingReportBuilder)
            throws MergeFailureException {
        Set<String> erroredNavigationIds = new HashSet<>();
        Map<String, NavigationXmlDocument> loadedNavigationMap =
                createNavigationMap(mergingReportBuilder, erroredNavigationIds);
        return NavGraphExpander.INSTANCE.expandNavGraphs(
                xmlDocument, loadedNavigationMap, mergingReportBuilder, erroredNavigationIds);
    }

    /**
     * Returns the namespace used to extract fully qualified class names: the configured namespace,
     * then the main manifest's package, then the empty string.
     */
    @NotNull
    private String resolveFqcnNamespace(@Nullable String originalMainManifestPackageName) {
        @NotNull final String namespace;
        if (mNamespace != null) {
            namespace = mNamespace;
        } else if (originalMainManifestPackageName != null) {
            namespace = originalMainManifestPackageName;
        } else {
            namespace = "";
        }
        return namespace;
    }

    /** Records the merged manifest text, the blame file, and the merged document in the report. */
    private void setMergedOutputs(
            @NotNull XmlDocument finalMergedDocument,
            @NotNull MergingReport.Builder mergingReportBuilder) {
        if (!mOptionalFeatures.contains(Invoker.Feature.SKIP_XML_STRING)) {
            mergingReportBuilder.setMergedDocument(
                    MergingReport.MergedManifestKind.MERGED, finalMergedDocument.prettyPrint());
        }

        mProcessCancellationChecker.check();

        // call blame after other optional features handled.
        if (!mOptionalFeatures.contains(Invoker.Feature.SKIP_BLAME)) {
            try {
                mergingReportBuilder.setMergedDocument(
                        MergingReport.MergedManifestKind.BLAME,
                        mergingReportBuilder.blame(finalMergedDocument));
            } catch (Exception e) {
                mLogger.error(e, "Error while saving blame file, build will continue");
            }
        }

        mergingReportBuilder.setMergedXmlDocument(finalMergedDocument);
    }

    private Map<String, NavigationXmlDocument> createNavigationMap(
            @NotNull MergingReport.Builder mergingReportBuilder,
            @NotNull Set<String> erroredNavigationIds)
            throws MergeFailureException {
        Map<String, NavigationXmlDocument> loadedNavigationMap = new HashMap<>();
        for (File navigationFile : mNavigationFiles) {
            mProcessCancellationChecker.check();
            String navigationId = navigationFile.getName().replaceAll("\\.xml$", "");
            if (loadedNavigationMap.get(navigationId) != null
                    || erroredNavigationIds.contains(navigationId)) {
                continue;
            }
            try (InputStream inputStream = mFileStreamProvider.getInputStream(navigationFile)) {
                loadedNavigationMap.put(
                        navigationId,
                        NavigationXmlLoader.INSTANCE.load(
                                navigationId, navigationFile, inputStream));
            } catch (Exception e) {
                if (mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)
                        && isXmlLoadException(e)) {
                    recordXmlParseError(
                            mergingReportBuilder, new SourceFile(navigationFile, navigationId), e);
                    erroredNavigationIds.add(navigationId);
                    continue;
                }
                throw new MergeFailureException(e);
            }
        }
        Gson gson = new GsonBuilder().create();
        for (File navigationJson : mNavigationJsons) {
            try {
                String jsonText = FileUtils.loadFileWithUnixLineSeparators(navigationJson);
                NavigationXmlDocumentData[] navDatas =
                        gson.fromJson(jsonText, NavigationXmlDocumentData[].class);
                for (NavigationXmlDocumentData navData : navDatas) {
                    String navigationId = navData.getName();
                    if (loadedNavigationMap.get(navigationId) != null
                            || erroredNavigationIds.contains(navigationId)) {
                        mLogger.info(
                                "Navigation file %s from %s is ignored (skipped).",
                                navigationId, navigationJson);
                        continue;
                    }
                    loadedNavigationMap.put(navigationId, new NavigationXmlDocument(navData));
                }
            } catch (IOException e) {
                throw new MergeFailureException(e);
            }
        }
        return loadedNavigationMap;
    }

    private static LoadedManifestInfo removeDynamicFeatureManifestSplitAttributeIfSpecified(
            @NotNull LoadedManifestInfo dynamicFeatureManifest,
            @NotNull MergingReport.Builder mergingReportBuilder) {
        Optional<XmlAttribute> splitAttribute =
                dynamicFeatureManifest
                        .getXmlDocument()
                        .getRootNode()
                        .getAttribute(XmlNode.fromXmlName(ATTR_SPLIT));
        if (splitAttribute.isPresent()) {
            String message =
                    String.format(
                            "Attribute '%1$s' was removed from %2$s.\n"
                                    + "The Android Gradle plugin includes it for you "
                                    + "when building your project.\n"
                                    + "See %3$s for details.",
                            ATTR_SPLIT,
                            splitAttribute.get().printPosition(),
                            SPLIT_IN_DYNAMIC_FEATURE);
            mergingReportBuilder.addMessage(
                    dynamicFeatureManifest.getXmlDocument().getSourceFile(),
                    MergingReport.Record.Severity.WARNING,
                    message);
            dynamicFeatureManifest.getXmlDocument().getRootNode().removeAttribute(ATTR_SPLIT);
            return new LoadedManifestInfo(
                    dynamicFeatureManifest, dynamicFeatureManifest.getXmlDocument());
        }

        return dynamicFeatureManifest;
    }

    /**
     * Processes optional features which are not already handled in merge()
     *
     * @param xmlDocument the resulting document after merging
     * @param mergingReport the merging report builder
     */
    private void processOptionalFeatures(
            @Nullable XmlDocument xmlDocument, @NotNull MergingReport.Builder mergingReport)
            throws MergeFailureException {
        Document document = Optional.ofNullable(xmlDocument).map(XmlDocument::getXml).orElse(null);
        if (document == null) {
            return;
        }

        // perform tools: annotations removal if requested.
        if (mOptionalFeatures.contains(Invoker.Feature.REMOVE_TOOLS_DECLARATIONS)) {
            ToolsInstructionsCleaner.cleanToolsReferences(mMergeType, xmlDocument, mLogger);
        }

        if (mOptionalFeatures.contains(Invoker.Feature.ADVANCED_PROFILING)) {
            addInternetPermission(xmlDocument);
        }

        if (mOptionalFeatures.contains(Invoker.Feature.TEST_ONLY)) {
            addTestOnlyAttribute(xmlDocument);
        }

        if (mOptionalFeatures.contains(Invoker.Feature.DEBUGGABLE)) {
            addDebuggableAttribute(xmlDocument);
        }

        if (mMergeType == MergeType.APPLICATION) {
            optionalAddApplicationTagIfMissing(xmlDocument);
        }

        if (mOptionalFeatures.contains(
                Invoker.Feature.ADD_ANDROIDX_MULTIDEX_APPLICATION_IF_NO_NAME)) {
            addMultiDexApplicationIfNoName(
                    xmlDocument, AndroidXConstants.MULTI_DEX_APPLICATION.newName());
        } else if (mOptionalFeatures.contains(
                Invoker.Feature.ADD_SUPPORT_MULTIDEX_APPLICATION_IF_NO_NAME)) {
            addMultiDexApplicationIfNoName(
                    xmlDocument, AndroidXConstants.MULTI_DEX_APPLICATION.oldName());
        }

        if (mOptionalFeatures.contains(Invoker.Feature.ADD_DYNAMIC_FEATURE_ATTRIBUTES)) {
            addFeatureSplitAttribute(xmlDocument, mFeatureName);
            adjustInstantAppFeatureSplitInfo(xmlDocument, mFeatureName);
            addUsesSplitTagsForDependencies(xmlDocument, mDependencyFeatureNames);
        }

        if (mOptionalFeatures.contains(Invoker.Feature.MAKE_AAPT_SAFE)) {
            createAaptSafeManifest(xmlDocument, mergingReport);
        }

        // If generated locale config is present set it if user locale config is not present.
        if (mMergeType == MergeType.APPLICATION && mGeneratedLocaleConfigAttribute != null) {
            addLocaleConfig(xmlDocument, mGeneratedLocaleConfigAttribute);
        }
    }

    /**
     * Creates a manifest suitable for use with AAPT by (1) substituting placeholders to an AAPT
     * friendly encoding and (2) removing any <nav-graph> tags. Saves the modified manifest as part
     * of the merging report. Does not mutate the passed in document.
     */
    @VisibleForTesting
    static void createAaptSafeManifest(
            @NotNull XmlDocument document, @NotNull MergingReport.Builder mergingReport)
            throws MergeFailureException {
        Pair<Document, Boolean> clonedDocument =
                document.cloneAndTransform(
                        node -> ensurePackageHasADot(node) || PlaceholderEncoder.encode(node),
                        ManifestMerger2::isNavGraphs);
        boolean isUpdated = clonedDocument.getSecond();
        mergingReport.setAaptSafeManifestUnchanged(!isUpdated);
        if (isUpdated) {
            mergingReport.setMergedDocument(
                    AAPT_SAFE, XmlDocument.prettyPrint(clonedDocument.getFirst()));
        }
    }

    private static boolean ensurePackageHasADot(Node node) {
        if (node.getParentNode() != null
                || !node.getNodeName().equals("manifest")
                || !(node instanceof Element)) {
            return false;
        }
        Element element = (Element) node;
        String manifestPackage = element.getAttribute(SdkConstants.ATTR_PACKAGE);
        if (manifestPackage.contains(".")) {
            return false;
        }
        element.setAttribute(SdkConstants.ATTR_PACKAGE, manifestPackage + ".for.verification");
        return true;
    }

    /**
     * Function checks whether the current node is {@link SdkConstants#TAG_NAV_GRAPH}.
     *
     * @param node the element to check
     */
    private static boolean isNavGraphs(@NotNull Node node) {
        return (node instanceof Element)
                && SdkConstants.TAG_NAV_GRAPH.equals(((Element) node).getTagName());
    }

    /**
     * Set android:testOnly="true" to ensure APK will be rejected by the Play store.
     *
     * @param document the document for which the testOnly attribute should be set to true.
     */
    private static void addTestOnlyAttribute(@NotNull XmlDocument document) {
        XmlElement manifest = document.getRootNode();
        manifest.applyToFirstChildElementOfType(
                ManifestModel.NodeTypes.APPLICATION,
                application ->
                        setAndroidAttribute(
                                application, SdkConstants.ATTR_TEST_ONLY, SdkConstants.VALUE_TRUE));
    }

    /**
     * Set android:debuggable="true"
     *
     * @param document the document for which the debuggable attribute should be set to true.
     */
    private static void addDebuggableAttribute(@NotNull XmlDocument document) {
        XmlElement manifest = document.getRootNode();
        manifest.applyToFirstChildElementOfType(
                ManifestModel.NodeTypes.APPLICATION,
                application ->
                        setAndroidAttribute(
                                application,
                                SdkConstants.ATTR_DEBUGGABLE,
                                SdkConstants.VALUE_TRUE));
    }

    /**
     * Adds android:name="{multiDexApplicationName}" if there is no value specified for that field.
     *
     * @param document the document for which the name attribute might be set.
     * @param multiDexApplicationName the FQCN of MultiDexApplication
     */
    private static void addMultiDexApplicationIfNoName(
            @NotNull XmlDocument document, @NotNull String multiDexApplicationName) {
        XmlElement manifest = document.getRootNode();
        manifest.applyToFirstChildElementOfType(
                ManifestModel.NodeTypes.APPLICATION,
                application ->
                        setAndroidAttributeIfMissing(
                                application, ATTR_NAME, multiDexApplicationName));
    }

    /**
     * Set the {@code featureSplit} attribute to {@code featureName} for the manifest element.
     *
     * @param document the document whose attributes are changed
     * @param featureName the feature name of this feature subproject.
     */
    private static void addFeatureSplitAttribute(
            @NotNull XmlDocument document, @NotNull String featureName) {
        XmlElement manifest = document.getRootNode();
        if (manifest == null) {
            return;
        }

        String attributeName = SdkConstants.ATTR_FEATURE_SPLIT;
        manifest.setAttribute(attributeName, featureName);
    }

    /**
     * Set android:localeConfig to a generated resource. Produces an error if a user set locale
     * config is present.
     *
     * @param document the document for which the localeConfig attribute should be set.
     * @param configLocation the string to set the locale config to.
     */
    private void addLocaleConfig(@NotNull XmlDocument document, @NotNull String configLocation) {
        XmlElement manifest = document.getRootNode();
        manifest.applyToFirstChildElementOfType(
                ManifestModel.NodeTypes.APPLICATION,
                application -> {
                    if (application
                            .getXml()
                            .hasAttributeNS(
                                    SdkConstants.ANDROID_URI, SdkConstants.ATTR_LOCALE_CONFIG)) {
                        String message =
                                "Locale config generation was requested but user locale config is"
                                    + " present in manifest. See"
                                    + " https://developer.android.com/r/studio-ui/build/automatic-per-app-languages";
                        mLogger.error(null, message);
                        throw new RuntimeException(message);
                    } else {
                        setAndroidAttribute(
                                application, SdkConstants.ATTR_LOCALE_CONFIG, configLocation);
                    }
                });
    }

    /**
     * Set the "android:splitName" attribute to {@code featureName} for every {@code activity},
     * {@code service} and {@code provider} element.
     *
     * @param document the document whose attributes are changed
     * @param featureName the value all of the changed attributes are set to
     */
    private static void adjustInstantAppFeatureSplitInfo(
            @NotNull XmlDocument document, @NotNull String featureName) {
        XmlElement manifest = document.getRootNode();
        if (manifest == null) {
            return;
        }

        manifest.applyToFirstChildElementOfType(
                ManifestModel.NodeTypes.APPLICATION,
                application -> {
                    List<ManifestModel.NodeTypes> elementNamesToUpdate =
                            Arrays.asList(
                                    ManifestModel.NodeTypes.ACTIVITY,
                                    ManifestModel.NodeTypes.SERVICE,
                                    ManifestModel.NodeTypes.PROVIDER);
                    for (ManifestModel.NodeTypes nodeType : elementNamesToUpdate) {
                        for (XmlElement elementToUpdate : application.getAllNodesByType(nodeType)) {
                            setAndroidAttribute(
                                    elementToUpdate, SdkConstants.ATTR_SPLIT_NAME, featureName);
                        }
                    }
                });
    }

    /**
     * Adds internet permission to document if not already present.
     *
     * @param document the document which gets edited if necessary.
     */
    private static void addInternetPermission(@NotNull XmlDocument document) {
        String permission = "android.permission.INTERNET";
        XmlElement manifest = document.getRootNode();
        ImmutableList<Element> usesPermissions =
                getChildElementsByName(manifest.getXml(), SdkConstants.TAG_USES_PERMISSION);
        for (Element usesPermission : usesPermissions) {
            if (permission.equals(
                    usesPermission.getAttributeNS(SdkConstants.ANDROID_URI, ATTR_NAME))) {
                return;
            }
        }
        XmlElement uses =
                new XmlElement(
                        document.getXml().createElement(SdkConstants.TAG_USES_PERMISSION),
                        document);
        // Add the node to the document before setting the attribute to make sure
        // the namespace prefix is found correctly.
        document.getRootNode().appendChild(uses);
        setAndroidAttribute(uses, ATTR_NAME, permission);
    }

    /**
     * Adds <uses-split> tags for feature-on-feature dependencies.
     *
     * @param dependencyFeatureNames the names of feature modules on which this depends, if any.
     */
    private static void addUsesSplitTagsForDependencies(
            @NotNull XmlDocument document, ImmutableList<String> dependencyFeatureNames) {
        XmlElement manifest = document.getRootNode();

        for (String usedSplitName : dependencyFeatureNames) {
            XmlElement usesSplit =
                    new XmlElement(
                            document.getXml().createElement(SdkConstants.TAG_USES_SPLIT), document);
            setAndroidAttribute(usesSplit, ATTR_NAME, usedSplitName);
            manifest.appendChild(usesSplit.getXml());
        }
    }

    /**
     * Adds <application> tag if missing as it is required by package manager in R and above.
     *
     * @param document the loaded manifest file
     */
    private static void optionalAddApplicationTagIfMissing(@NotNull XmlDocument document) {
        XmlElement manifest = document.getRootNode();

        if (manifest.getXml().getElementsByTagName(SdkConstants.TAG_APPLICATION).getLength() > 0)
            return;

        Element application = document.getXml().createElement(SdkConstants.TAG_APPLICATION);
        manifest.appendChild(application);
    }

    /**
     * Set an Android-namespaced XML attribute on the given node.
     *
     * @param node Node in which to set the attribute; must be part of a document
     * @param localName Non-prefixed attribute name
     * @param value value of the attribute
     */
    public static void setAndroidAttribute(XmlElement node, String localName, String value) {
        String prefix =
                XmlUtils.lookupNamespacePrefix(
                        node.getXml(),
                        SdkConstants.ANDROID_URI,
                        SdkConstants.ANDROID_NS_NAME,
                        true);
        node.setAttributeNS(SdkConstants.ANDROID_URI, prefix + ":" + localName, value);
    }

    /**
     * Set an Android-namespaced XML attribute on the given node, if that attribute is missing.
     *
     * @param node Node in which to set the attribute; must be part of a document
     * @param localName Non-prefixed attribute name
     * @param value value of the attribute
     * @return whether the attribute was set (i.e., whether it was missing previously)
     */
    static boolean setAndroidAttributeIfMissing(XmlElement node, String localName, String value) {
        if (!node.getXml().hasAttributeNS(SdkConstants.ANDROID_URI, localName)) {
            setAndroidAttribute(node, localName, value);
            return true;
        }
        return false;
    }

    /**
     * Returns a list of elements which are the immediate children of the given element and have the
     * given name.
     *
     * @param element the immediate parent of any elements in the returned list
     * @param name the name of any elements in the returned list
     * @return the list (possibly empty) of children elements with the given name
     */
    @NotNull
    public static ImmutableList<Element> getChildElementsByName(
            @NotNull Element element, @NotNull String name) {
        ImmutableList.Builder<Element> childListBuilder = ImmutableList.builder();
        NodeList childNodes = element.getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node childNode = childNodes.item(i);
            if (childNode instanceof Element && name.equals(childNode.getNodeName())) {
                childListBuilder.add((Element) childNode);
            }
        }
        return childListBuilder.build();
    }

    /**
     * Returns the {@link FileStreamProvider} used by this manifest merger. Use this to read files
     * if you need to access the content of a {@link XmlDocument}.
     */
    @SuppressWarnings("unused") // Allow future library usage, if necessary
    @NotNull
    public FileStreamProvider getFileStreamProvider() {
        return mFileStreamProvider;
    }

    /**
     * Creates the merging report file.
     * @param mergingReport the merging activities report to serialize.
     */
    private void writeReport(@NotNull MergingReport mergingReport) {
        FileWriter fileWriter = null;
        try {
            if (!mReportFile.isPresent()
                    || !mReportFile.get().getParentFile().exists()
                            && !mReportFile.get().getParentFile().mkdirs()) {
                mLogger.warning(
                        String.format(
                                "Cannot create %1$s manifest merger report file, "
                                        + "build will continue but merging activities "
                                        + "will not be documented",
                                mReportFile.get().getAbsolutePath()));
            } else {
                fileWriter = new FileWriter(mReportFile.get());
                mergingReport.getActions().log(fileWriter);
            }
        } catch (IOException e) {
            mLogger.warning(String.format(
                    "Error '%1$s' while writing the merger report file, "
                            + "build can continue but merging activities "
                            + "will not be documented ",
                    e.getMessage()));
        } finally {
            if (fileWriter != null) {
                try {
                    fileWriter.close();
                } catch (IOException e) {
                    mLogger.warning(String.format(
                            "Error '%1$s' while closing the merger report file, "
                                    + "build can continue but merging activities "
                                    + "will not be documented ",
                            e.getMessage()));
                }
            }
        }
    }

    /**
     * shorten recursively all attributes that are package dependent of the passed nodes and all its
     * child nodes.
     *
     * @param namespace the namespace to search for and extract.
     * @param xmlElement the xml element to process recursively.
     */
    private static void extractFqcns(@NotNull String namespace, @NotNull XmlElement xmlElement) {
        for (XmlAttribute xmlAttribute : xmlElement.getAttributes()) {
            if (xmlAttribute.getModel() != null && xmlAttribute.getModel().isPackageDependent()) {
                String value = xmlAttribute.getValue();
                if (value.startsWith(namespace + ".")) {
                    xmlAttribute.setValue(value.substring(namespace.length()));
                }
            }
        }
        for (XmlElement child : xmlElement.getMergeableElements()) {
            extractFqcns(namespace, child);
        }
    }

    /**
     * In {@link MergeType#LIBRARY} merges with overlays, {@link #merge()} overwrites the merged DOM
     * {@code package} attribute back to {@code main}'s declared package after {@link
     * #performSystemPropertiesInjection}. Masking {@link ManifestSystemProperty.Document#PACKAGE}
     * on the {@link XmlDocument} resolver before actions are recorded keeps in-memory keys and
     * {@link Actions#getResultingSourceMapping} aligned with reloading the merged manifest from
     * disk. Without overlays, {@code performSystemPropertiesInjection()} mutates {@code main}'s DOM
     * first, so the override remains on disk and must not be masked.
     */
    private boolean shouldMaskDocumentPackageOverride(@Nullable String mainDomPackage) {
        return mMergeType == MergeType.LIBRARY
                && !mFlavorsAndBuildTypeFiles.isEmpty()
                && !Strings.isNullOrEmpty(mainDomPackage);
    }

    private static KeyBasedValueResolver<ManifestSystemProperty> withoutPackageOverride(
            @NotNull KeyBasedValueResolver<ManifestSystemProperty> delegate) {
        return key ->
                key == ManifestSystemProperty.Document.PACKAGE ? null : delegate.getValue(key);
    }

    /**
     * Load an xml file and perform placeholder substitution
     *
     * @param manifestInfo the android manifest information like if it is a library, an overlay or a
     *     main manifest file.
     * @param selectors all the libraries selectors
     * @param mergingReportBuilder the merging report to store events and errors.
     * @param namespace the namespace to use to create or shorten fully qualified class names in the
     *     manifest; if null, we use the manifest's original package attribute, if present.
     * @param mainManifestInfo already-loaded main manifest when loading an overlay, or {@code null}
     *     when loading the main manifest itself.
     * @return a loaded manifest info.
     * @throws MergeFailureException if the merging cannot be completed successfully.
     */
    @NotNull
    private LoadedManifestInfo load(
            @NotNull ManifestInfo manifestInfo,
            @NotNull KeyResolver<String> selectors,
            @NotNull MergingReport.Builder mergingReportBuilder,
            @Nullable String namespace,
            @Nullable LoadedManifestInfo mainManifestInfo)
            throws MergeFailureException {

        File xmlFile = manifestInfo.mLocation;
        XmlDocument xmlDocument;
        try (InputStream inputStream = mFileStreamProvider.getInputStream(xmlFile)) {
            Document domDocument = PositionXmlParser.parse(inputStream);
            Element rootElement = domDocument.getDocumentElement();
            String mainDomPackage =
                    mainManifestInfo == null
                            ? (rootElement != null ? rootElement.getAttribute("package") : null)
                            : mainManifestInfo
                                    .getXmlDocument()
                                    .getRootNode()
                                    .getXml()
                                    .getAttribute("package");
            KeyBasedValueResolver<ManifestSystemProperty> documentPropertyResolver =
                    shouldMaskDocumentPackageOverride(mainDomPackage)
                            ? withoutPackageOverride(mSystemPropertyResolver)
                            : mSystemPropertyResolver;
            xmlDocument =
                    XmlLoader.load(
                            domDocument,
                            selectors,
                            documentPropertyResolver,
                            manifestInfo.mName,
                            xmlFile,
                            manifestInfo.getType(),
                            namespace,
                            mModel,
                            mergingReportBuilder);
        } catch (Exception e) {
            throw new MergeFailureException("Error parsing " + xmlFile.getAbsolutePath(), e);
        }

        MergingReport.Builder builder =
                manifestInfo.getType() == XmlDocument.Type.MAIN
                        ? mergingReportBuilder
                        : new MergingReport.Builder(mergingReportBuilder.getLogger());

        // perform place holder substitution, this is necessary to do so early in case placeholders
        // are used in key attributes.
        MergingReport.Record.Severity severity =
                !mMergeType.isFullPlaceholderSubstitutionRequired()
                        ? MergingReport.Record.Severity.INFO
                        : MergingReport.Record.Severity.ERROR;
        String fallbackPackageName =
                mainManifestInfo == null
                        ? null
                        : mainManifestInfo
                                .getXmlDocument()
                                .getPackage()
                                .map(XmlAttribute::getValue)
                                .orElse(null);
        String placeholderPackageName =
                xmlDocument.getPackage().map(XmlAttribute::getValue).orElse(fallbackPackageName);
        performPlaceHolderSubstitution(xmlDocument, placeholderPackageName, builder, severity);

        builder.getActionRecorder().recordAddedNodeAction(xmlDocument.getRootNode(), false);

        mProcessCancellationChecker.check();

        return new LoadedManifestInfo(manifestInfo, xmlDocument);
    }

    private void performPlaceHolderSubstitution(
            @NotNull XmlDocument xmlDocument,
            @Nullable String originalMainManifestPackageName,
            @NotNull MergingReport.Builder mergingReportBuilder,
            @NotNull MergingReport.Record.Severity severity) {

        if (mOptionalFeatures.contains(Invoker.Feature.NO_PLACEHOLDER_REPLACEMENT)) {
            return;
        }

        // check for placeholders presence, switch first the packageName and applicationId if
        // it is not explicitly set, unless dealing with a LIBRARY MergeType.
        // In case of a LIBRARY MergeType, we don't replace packageName or applicationId,
        // unless they're already specified in mPlaceHolderValues.
        Map<String, Object> finalPlaceHolderValues = mPlaceHolderValues;
        if (!mPlaceHolderValues.containsKey(APPLICATION_ID)
                && mMergeType != MergeType.LIBRARY
                && originalMainManifestPackageName != null) {
            // add all existing placeholders except package name that will be swapped.
            ImmutableMap.Builder<String, Object> builder = ImmutableMap.builder();
            for (Map.Entry<String, Object> entry : mPlaceHolderValues.entrySet()) {
                if (!entry.getKey().equals(PACKAGE_NAME)) {
                    builder.put(entry);
                }
            }
            builder.put(PACKAGE_NAME, originalMainManifestPackageName);
            builder.put(APPLICATION_ID, originalMainManifestPackageName);
            finalPlaceHolderValues = builder.build();
        }

        KeyBasedValueResolver<String> placeHolderValueResolver =
                new MapBasedKeyBasedValueResolver<>(finalPlaceHolderValues);
        PlaceholderHandler.visit(
                severity, xmlDocument, placeHolderValueResolver, mergingReportBuilder);
    }

    // merge the optionally existing xmlDocument with a lower priority xml file.
    private Optional<XmlDocument> merge(
            @Nullable XmlDocument xmlDocument,
            @NotNull LoadedManifestInfo lowerPriorityDocument,
            @NotNull MergingReport.Builder mergingReportBuilder) {

        boolean validateExtractNativeLibsFromSources =
                mSystemPropertyResolver.getValue(
                                ManifestSystemProperty.Application.EXTRACT_NATIVE_LIBS)
                        != null;

        Boolean higherPriorityExtractNativeLibsValue =
                PreValidator.getExtractNativeLibsValue(xmlDocument);
        boolean validateExtractNativeLibsFromDependencies =
                mOptionalFeatures.contains(
                                Invoker.Feature.VALIDATE_EXTRACT_NATIVE_LIBS_FROM_DEPENDENCIES)
                        && !Boolean.TRUE.equals(higherPriorityExtractNativeLibsValue);

        MergingReport.Result validationResult =
                PreValidator.validate(
                        mergingReportBuilder,
                        lowerPriorityDocument.getXmlDocument(),
                        validateExtractNativeLibsFromSources,
                        validateExtractNativeLibsFromDependencies);

        if (validationResult == MergingReport.Result.ERROR
                && !mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)) {
            mergingReportBuilder.addMessage(
                    lowerPriorityDocument.getXmlDocument().getSourceFile(),
                    MergingReport.Record.Severity.ERROR,
                    "Validation failed, exiting");
            return Optional.empty();
        }

        Optional<XmlDocument> result;
        if (xmlDocument != null) {
            result =
                    xmlDocument.merge(
                            lowerPriorityDocument.getXmlDocument(),
                            mergingReportBuilder,
                            !mOptionalFeatures.contains(
                                    Invoker.Feature.NO_IMPLICIT_PERMISSION_ADDITION),
                            mOptionalFeatures.contains(Invoker.Feature.DISABLE_MINSDKLIBRARY_CHECK),
                            mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS),
                            mProcessCancellationChecker);
        } else {
            // exhaustiveSearch is true in recordAddedNodeAction() below because some of this
            // manifest's nodes might have already been recorded from the loading of
            // the main manifest, but we want to record any unrecorded descendants.
            // e.g., if the main manifest did not contain any meta-data nodes below its
            // application node, we still want to record the addition of any such
            // meta-data nodes this manifest contains.
            mergingReportBuilder
                    .getActionRecorder()
                    .recordAddedNodeAction(
                            lowerPriorityDocument.getXmlDocument().getRootNode(), true);
            result = Optional.of(lowerPriorityDocument.getXmlDocument());
        }

        // if requested, dump each intermediary merging stage into the report.
        if (mOptionalFeatures.contains(Invoker.Feature.KEEP_INTERMEDIARY_STAGES)
                && result.isPresent()) {
            mergingReportBuilder.addMergingStage(result.get().prettyPrint());
        }

        return result;
    }

    private List<LoadedManifestInfo> loadLibraries(
            @NotNull SelectorResolver selectors,
            @NotNull MergingReport.Builder mergingReportBuilder,
            @Nullable String originalMainManifestPackageName)
            throws MergeFailureException {

        ImmutableList.Builder<LoadedManifestInfo> loadedLibraryDocuments = ImmutableList.builder();

        for (Pair<String, File> libraryFile : Sets.newLinkedHashSet(mLibraryFiles)) {
            mLogger.verbose("Loading library manifest " + libraryFile.getSecond().getPath());
            ManifestInfo manifestInfo =
                    new ManifestInfo(
                            libraryFile.getFirst(),
                            libraryFile.getSecond(),
                            XmlDocument.Type.LIBRARY);
            File xmlFile = manifestInfo.mLocation;
            XmlDocument libraryDocument;
            try {
                Optional<Document> document =
                        Optional.ofNullable(mManifestDocumentProvider)
                                .flatMap(provider -> provider.getManifestDocument(xmlFile));
                if (document.isPresent()) {
                    libraryDocument =
                            XmlLoader.load(
                                    document.get(),
                                    selectors,
                                    mSystemPropertyResolver,
                                    manifestInfo.mName,
                                    xmlFile,
                                    XmlDocument.Type.LIBRARY,
                                    null, /* namespace */
                                    mModel,
                                    mergingReportBuilder);
                } else {
                    try (InputStream inputStream = mFileStreamProvider.getInputStream(xmlFile)) {
                        libraryDocument =
                                XmlLoader.load(
                                        selectors,
                                        mSystemPropertyResolver,
                                        manifestInfo.mName,
                                        xmlFile,
                                        inputStream,
                                        XmlDocument.Type.LIBRARY,
                                        null, /* namespace */
                                        mModel,
                                        mergingReportBuilder);
                    }
                }
            } catch (Exception e) {
                if (mOptionalFeatures.contains(Invoker.Feature.KEEP_GOING_AFTER_ERRORS)
                        && isXmlLoadException(e)) {
                    recordXmlParseError(
                            mergingReportBuilder, new SourceFile(xmlFile, manifestInfo.mName), e);
                    mProcessCancellationChecker.check();
                    continue;
                }
                throw new MergeFailureException(e);
            }
            // extract the package name...
            String libraryNamespace = libraryDocument.getNamespace();
            // save it in the selector instance.
            if (!Strings.isNullOrEmpty(libraryNamespace)) {
                selectors.addSelector(libraryNamespace, libraryFile.getFirst());
            }

            // perform placeholder substitution, this is useful when the library is using
            // a placeholder in a key element, we however do not need to record these
            // substitutions so feed it with a fake merging report.
            MergingReport.Builder builder =
                    new MergingReport.Builder(mergingReportBuilder.getLogger());
            builder.getActionRecorder().recordAddedNodeAction(libraryDocument.getRootNode(), false);
            performPlaceHolderSubstitution(
                    libraryDocument,
                    originalMainManifestPackageName,
                    builder,
                    MergingReport.Record.Severity.INFO);
            if (builder.hasErrors()) {
                // we log the errors but continue, in case the error is of no consequence
                // to the application consuming the library.
                builder.build().log(mLogger);
            }

            LoadedManifestInfo info = new LoadedManifestInfo(manifestInfo, libraryDocument);

            loadedLibraryDocuments.add(info);

            mProcessCancellationChecker.check();
        }

        return loadedLibraryDocuments.build();
    }

    private static boolean isXmlLoadException(@Nullable Throwable throwable) {
        return throwable instanceof IOException
                || throwable instanceof SAXException
                || throwable instanceof ParserConfigurationException;
    }

    private static void recordXmlParseError(
            @NotNull MergingReport.Builder reportBuilder,
            @NotNull SourceFile sourceFile,
            @NotNull Throwable error) {
        SourcePosition position = SourcePosition.UNKNOWN;
        if (error instanceof SAXParseException) {
            SAXParseException saxParseException = (SAXParseException) error;
            int line = saxParseException.getLineNumber();
            int column = saxParseException.getColumnNumber();
            if (line > 0) {
                // SAXParseException uses 1-based line and column numbers; SourcePosition is
                // 0-based. If the column is unknown, fall back to the start of the line rather
                // than -1, since some consumers (e.g. file links in Studio's Merged Manifest
                // view) can't handle a negative column.
                position = new SourcePosition(line - 1, column > 0 ? column - 1 : 0, -1);
            }
        }
        String detail = error.getMessage();
        String message =
                !Strings.isNullOrEmpty(detail)
                        ? "Error parsing " + sourceFile.print(true) + ": " + detail
                        : "Error parsing " + sourceFile.print(true);
        reportBuilder.addMessage(
                new SourceFilePosition(sourceFile, position),
                MergingReport.Record.Severity.ERROR,
                message);
    }

    /**
     * Checks whether all manifests have unique namespaces. If the strict mode is enabled it will
     * result in an error for namespace collisions, otherwise it will result in a warning.
     */
    private static void checkUniqueNamespaces(
            @NotNull LoadedManifestInfo loadedMainManifestInfo,
            @NotNull List<LoadedManifestInfo> libraries,
            @NotNull List<String> allowedNonUniqueNamespaces,
            @NotNull MergingReport.Builder mergingReportBuilder,
            boolean strictUniqueNamespaceCheck) {
        Multimap<String, LoadedManifestInfo> uniqueNamespaceMap = ArrayListMultimap.create();

        if (!Strings.isNullOrEmpty(loadedMainManifestInfo.getNamespace())) {
            uniqueNamespaceMap.put(loadedMainManifestInfo.getNamespace(), loadedMainManifestInfo);
        }

        libraries.stream()
                .filter(l -> !Strings.isNullOrEmpty(l.getNamespace()))
                .forEach(l -> uniqueNamespaceMap.put(l.getNamespace(), l));

        uniqueNamespaceMap.asMap().entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .forEach(
                        e -> {
                            Collection<String> offendingTargets =
                                    e.getValue().stream()
                                            .map(ManifestInfo::getName)
                                            .collect(Collectors.toList());
                            String repeatedNamespaceMessage =
                                    "Namespace '"
                                            + e.getKey()
                                            + "' is used in multiple modules and/or libraries: "
                                            + Joiner.on(", ").join(offendingTargets)
                                            + ". Please ensure that all modules and libraries have"
                                            + " a unique namespace. For more information, see"
                                            + " https://developer.android.com/studio/build/configure-app-module#set-namespace";
                            // We know that there is at least one because of the
                            // filter check.
                            LoadedManifestInfo info = e.getValue().stream().findFirst().get();
                            // Report only once per error, since the error message contains the path
                            // to all manifests with the repeated namespace.

                            mergingReportBuilder.addMessage(
                                    info.getXmlDocument().getSourceFile(),
                                    getNonUniqueNamespaceSeverity(
                                            allowedNonUniqueNamespaces,
                                            e.getKey(),
                                            strictUniqueNamespaceCheck),
                                    repeatedNamespaceMessage);
                        });
    }

    /** Returns the correct logging severity for a clashing namespace. */
    private static MergingReport.Record.Severity getNonUniqueNamespaceSeverity(
            @NotNull List<String> allowedNonUniqueNamespaces,
            String namespace,
            boolean strictMode) {
        // If we've allowed a library namespace to be non-unique, only report in info.
        if (allowedNonUniqueNamespaces.contains(namespace))
            return MergingReport.Record.Severity.INFO;

        return strictMode
                ? MergingReport.Record.Severity.ERROR
                : MergingReport.Record.Severity.WARNING;
    }

    /**
     * Creates a new {@link Invoker} instance to invoke the merging tool to merge manifest files for
     * an application.
     *
     * @param mainManifestFile application main manifest file.
     * @param logger the logger interface to use.
     * @return an {@link Invoker} instance that will allow further customization and trigger the
     *     merging tool.
     */
    @NotNull
    public static Invoker newMerger(
            @NotNull File mainManifestFile, @NotNull ILogger logger, @NotNull MergeType mergeType) {
        return new Invoker(mainManifestFile, logger, mergeType, XmlDocument.Type.MAIN);
    }

    /**
     * Defines the merging type expected from the tool.
     */
    public enum MergeType {
        /**
         * Application merging type is used when packaging an application with a set of imported
         * libraries. The resulting merged android manifest is final and is not expected to be
         * imported in another application.
         */
        APPLICATION(true, true),

        /**
         * Library merging type is used when packaging a library. The resulting android manifest
         * file will not merge in all the imported libraries this library depends on. Also the tools
         * annotations will not be removed as they can be useful when later importing the resulting
         * merged android manifest into an application.
         */
        LIBRARY(false, false);

        private final boolean isKeepToolsAttributeRequired;
        private final boolean isFullPlaceholderSubstitutionRequired;

        /**
         * Return true if the localName attribute should be removed from the node declaring it.
         *
         * @param localName the XML no namespace local name
         */
        public boolean isKeepToolsAttributeRequired(String localName, String value) {
            return isKeepToolsAttributeRequired
                    && !(NodeOperationType.REQUIRED_BY_PRIVACY_SANDBOX_SDK_ATTRIBUTE_NAME.equals(
                                    localName)
                            && value.equals(SdkConstants.VALUE_TRUE));
        }

        public boolean isFullPlaceholderSubstitutionRequired() {
            return isFullPlaceholderSubstitutionRequired;
        }

        MergeType(boolean isKeepToolsAttributeRequired, boolean isFullPlaceholderSubstitutionRequired) {
            this.isKeepToolsAttributeRequired = isKeepToolsAttributeRequired;
            this.isFullPlaceholderSubstitutionRequired = isFullPlaceholderSubstitutionRequired;
        }
    }

    /**
     * Defines a property that can add or override itself into an XML document.
     */
    public interface AutoAddingProperty {

        /**
         * Add itself (possibly just override the current value) with the passed value
         * @param actionRecorder to record actions.
         * @param document the xml document to add itself to.
         * @param value the value to set of this property.
         */
        void addTo(@NotNull ActionRecorder actionRecorder,
                @NotNull XmlDocument document,
                @NotNull String value);
    }

    /**
     * Perform {@link ManifestSystemProperty} injection.
     *
     * @param mergingReport to log actions and errors.
     * @param xmlDocument the xml document to inject into.
     */
    protected void performSystemPropertiesInjection(
            @NotNull MergingReport.Builder mergingReport, @NotNull XmlDocument xmlDocument) {
        for (ManifestSystemProperty manifestSystemProperty : ManifestSystemProperty.getValues()) {
            String propertyOverride = mSystemPropertyResolver.getValue(manifestSystemProperty);
            if (propertyOverride != null) {
                validateSdkVersionOverride(
                        mergingReport, xmlDocument, manifestSystemProperty, propertyOverride);
                manifestSystemProperty.addTo(
                        mergingReport.getActionRecorder(), xmlDocument, propertyOverride);
            }
        }
    }

    /**
     * Reports an error if an injected min, target or max sdk version cannot be parsed. Unlike values
     * declared in the manifest, injected values are not otherwise validated, so without this an
     * invalid value would silently disable sdk-dependent checks such as {@link
     * #checkExportedDeclaration}.
     *
     * <p>Injected values do not go through placeholder substitution, so a placeholder is rejected
     * too rather than being treated as an unknown future platform.
     *
     * <p>The error is reported against the main manifest file without a position, since the value
     * comes from the build rather than from the manifest contents.
     */
    private static void validateSdkVersionOverride(
            @NotNull MergingReport.Builder mergingReport,
            @NotNull XmlDocument xmlDocument,
            @NotNull ManifestSystemProperty manifestSystemProperty,
            @NotNull String propertyOverride) {
        if (!(manifestSystemProperty instanceof ManifestSystemProperty.UsesSdk)) {
            return;
        }
        if (PlaceholderHandler.isPlaceHolder(propertyOverride)
                || XmlDocument.getApiLevelFromAttribute(propertyOverride)
                        == XmlDocument.INVALID_SDK_VERSION) {
            mergingReport.addMessage(
                    xmlDocument.getSourceFile(),
                    MergingReport.Record.Severity.ERROR,
                    String.format(
                            "Invalid value for %1$s provided by the build (DSL or variant API),"
                                    + " value:%2$s",
                            ManifestSystemPropertyKt.toCamelCase(manifestSystemProperty),
                            propertyOverride));
        }
    }

    /**
     * A {@linkplain ManifestDocumentProvider} provides the merged manifest XML {@link Document}
     * instance for the project a given {@link File} belongs to.
     */
    public interface ManifestDocumentProvider {
        /**
         * Gets a Merged manifest XML document for the given file's project. Returns
         * Optional.empty() when the document is unavailable. ManifestMerger process falls back to
         * the {@link FileStreamProvider} when the document is not available.
         *
         * @param file the file handle
         * @return the contents of the file
         */
        Optional<Document> getManifestDocument(@NotNull File file);
    }

    /**
     * A {@linkplain FileStreamProvider} provides (buffered, if necessary) {@link InputStream}
     * instances for a given {@link File} handle. Consider providing a {@link
     * ManifestDocumentProvider} when manifest DOM is available.
     */
    public static class FileStreamProvider {
        /**
         * Creates a reader for the given file -- which may not necessarily read the contents of the
         * file on disk. For example, in the IDE, the client will map the file handle to a document in
         * the editor, and read the current contents of that editor whether or not it has been saved.
         * <p>
         * This method is responsible for providing its own buffering, if necessary (e.g. when
         * reading from disk, make sure you wrap the file stream in a buffering input stream.)
         *
         * @param file the file handle
         * @return the contents of the file
         * @throws FileNotFoundException if the file handle is invalid
         */
        protected InputStream getInputStream(@NotNull File file) throws IOException {
            return new BufferedInputStream(new FileInputStream(file));
        }
    }

    public interface ProcessCancellationChecker {
        /**
         * @throws com.intellij.openapi.progress.ProcessCanceledException if the progress indicator
         * associated with the current thread has been canceled.
         * @see com.intellij.openapi.progress.ProgressManager#checkCanceled()
         */
        void check();
    }

    private void checkExportedDeclaration(
            XmlDocument finalMergedDocument, MergingReport.Builder mergingReportBuilder) {
        String targetSdkVersion = finalMergedDocument.getTargetSdkVersion(mergingReportBuilder);
        int targetSdkApi = XmlDocument.getApiLevelFromAttribute(targetSdkVersion);
        if (targetSdkApi == XmlDocument.INVALID_SDK_VERSION) {
            // An invalid targetSdkVersion has already been reported as an error, either when the
            // manifest attribute was read or when the build override was injected. The exported
            // requirement depends on the target API level, so it cannot be evaluated here.
            return;
        }
        if (targetSdkApi > 30) {
            Optional<XmlElement> element =
                    finalMergedDocument
                            .getRootNode()
                            .getNodeByTypeAndKey(ManifestModel.NodeTypes.APPLICATION, null);
            if (element.isEmpty()) {
                return;
            }
            XmlElement applicationElement = element.get();

            checkIfExportedIsNeeded(
                    applicationElement.getAllNodesByType(ManifestModel.NodeTypes.ACTIVITY),
                    mergingReportBuilder);

            checkIfExportedIsNeeded(
                    applicationElement.getAllNodesByType(ManifestModel.NodeTypes.ACTIVITY_ALIAS),
                    mergingReportBuilder);

            checkIfExportedIsNeeded(
                    applicationElement.getAllNodesByType(ManifestModel.NodeTypes.SERVICE),
                    mergingReportBuilder);

            checkIfExportedIsNeeded(
                    applicationElement.getAllNodesByType(ManifestModel.NodeTypes.RECEIVER),
                    mergingReportBuilder);
        }
    }

    private void checkIfExportedIsNeeded(
            List<XmlElement> list, MergingReport.Builder mergingReportBuilder) {
        for (XmlElement element : list) {
            if (element.getAllNodesByType(ManifestModel.NodeTypes.INTENT_FILTER).size() > 0
                    && !element.getXml()
                            .hasAttributeNS(SdkConstants.ANDROID_URI, SdkConstants.ATTR_EXPORTED)) {
                mergingReportBuilder.addMessage(
                        element,
                        MergingReport.Record.Severity.ERROR,
                        String.format(
                                "android:exported needs to be explicitly specified for element"
                                    + " <%s>. Apps targeting Android 12 and higher are required to"
                                    + " specify an explicit value for `android:exported` when the"
                                    + " corresponding component has an intent filter defined. See"
                                    + " https://developer.android.com/guide/topics/manifest/activity-element#exported"
                                    + " for details.",
                                element.getId()));
            }
        }
    }

    private void stripTargetSdk(@NotNull XmlDocument xmlDocument) {
        Optional<XmlElement> usesSdk = xmlDocument.getByTypeAndKey(USES_SDK, null);
        usesSdk.ifPresent(
                xmlElement ->
                        xmlElement
                                .removeAttributeNS(
                                        SdkConstants.ANDROID_URI,
                                        SdkConstants.ATTR_TARGET_SDK_VERSION));
    }

    /**
     * Marks a {@link XmlDocument.Type#LIBRARY} manifest so its {@code <instrumentation>} elements
     * are ignored during merge without mutating its underlying DOM (which may be a cached {@link
     * Document} from {@link ManifestDocumentProvider}), and records a warning naming the library.
     */
    private static void ignoreLibraryInstrumentationElements(
            @NotNull LoadedManifestInfo libraryDocument,
            @NotNull MergingReport.Builder mergingReportBuilder) {
        XmlDocument xmlDocument = libraryDocument.getXmlDocument();
        ImmutableList.Builder<XmlElement> instrumentationBuilder = ImmutableList.builder();
        collectNodesByType(
                xmlDocument.getRootNode(),
                ManifestModel.NodeTypes.INSTRUMENTATION,
                instrumentationBuilder);
        ImmutableList<XmlElement> instrumentationElements = instrumentationBuilder.build();
        xmlDocument.setIgnoreLibraryInstrumentation(true);
        if (instrumentationElements.isEmpty()) {
            return;
        }
        String libraryName =
                !Strings.isNullOrEmpty(libraryDocument.getName())
                        ? libraryDocument.getName()
                        : libraryDocument.getLocation().getName();
        for (XmlElement instrumentationElement : instrumentationElements) {
            mergingReportBuilder
                    .getActionRecorder()
                    .recordNodeAction(instrumentationElement, Actions.ActionType.REJECTED);
            mergingReportBuilder.addMessage(
                    instrumentationElement,
                    MergingReport.Record.Severity.WARNING,
                    String.format(
                            "Element <instrumentation> from library %1$s is ignored because"
                                    + " libraries cannot declare <instrumentation>.",
                            libraryName));
        }
    }

    private static void collectNodesByType(
            @NotNull XmlElement element,
            @NotNull ManifestModel.NodeTypes type,
            @NotNull ImmutableList.Builder<XmlElement> result) {
        for (XmlElement child : element.getMergeableElements()) {
            if (child.isA(type)) {
                result.add(child);
            } else {
                collectNodesByType(child, type, result);
            }
        }
    }

    /**
     * This class will hold all invocation parameters for the manifest merging tool.
     *
     * <p>There are broadly three types of input to the merging tool :
     *
     * <ul>
     *   <li>Build types and flavors overriding manifests
     *   <li>Application main manifest
     *   <li>Library manifest files
     * </ul>
     *
     * Only the main manifest file is a mandatory parameter.
     *
     * <p>High level description of the merging will be as follow :
     *
     * <ol>
     *   <li>Build type and flavors will be merged first in the order they were added. Highest
     *       priority file added first, lowest added last.
     *   <li>Resulting document is merged with lower priority application main manifest file.
     *   <li>Resulting document is merged with each library file manifest file in the order they
     *       were added. Highest priority added first, lowest added last.
     *   <li>Resulting document is returned as results of the merging process.
     * </ol>
     */
    public static class Invoker {

        protected final File mMainManifestFile;

        protected final ImmutableMap.Builder<ManifestSystemProperty, Object>
                mSystemProperties = new ImmutableMap.Builder<>();

        @NotNull
        protected final ILogger mLogger;

        @NotNull
        protected final ImmutableMap.Builder<String, Object> mPlaceholders =
                new ImmutableMap.Builder<>();

        @NotNull
        private final ImmutableList.Builder<Pair<String, File>> mLibraryFilesBuilder =
                new ImmutableList.Builder<>();

        @NotNull
        private final ImmutableList.Builder<File> mFlavorsAndBuildTypeFiles =
                new ImmutableList.Builder<>();

        @NotNull
        private final ImmutableList.Builder<Feature> mFeaturesBuilder =
                new ImmutableList.Builder<>();

        @NotNull
        private final MergeType mMergeType;
        @NotNull private  XmlDocument.Type mDocumentType;
        @Nullable private File mReportFile;

        @Nullable
        private FileStreamProvider mFileStreamProvider;

        @Nullable private ManifestDocumentProvider mManifestDocumentProvider;

        @Nullable
        private ProcessCancellationChecker mProcessCancellationChecker;

        @NotNull private String mFeatureName;

        @Nullable private String mNamespace;

        @NotNull
        private final ImmutableList.Builder<File> mNavigationFilesBuilder =
                new ImmutableList.Builder<>();

        @NotNull
        private final ImmutableList.Builder<File> mNavigationJsonsBuilder =
                new ImmutableList.Builder<>();

        @NotNull
        private final ImmutableList.Builder<String> mDependencyFeatureNamesBuilder =
                new ImmutableList.Builder<>();

        @NotNull
        private final ImmutableList.Builder<String> mAllowedNonUniqueNamespaces =
                new ImmutableList.Builder<>();

        @Nullable private String mGeneratedLocaleConfigAttribute = null;

        /**
         * Sets a value for a {@link ManifestSystemProperty}
         *
         * @param override the property to set
         * @param value the value for the property
         * @return itself.
         */
        @NotNull
        public Invoker setOverride(
                @NotNull ManifestSystemProperty override, @NotNull String value) {
            mSystemProperties.put(override, value);
            return this;
        }

        /**
         * Adds placeholders names and associated values for substitution.
         * @return itself.
         */
        @NotNull
        public Invoker setPlaceHolderValues(@NotNull Map<String, Object> keyValuePairs) {
            mPlaceholders.putAll(keyValuePairs);
            return this;
        }

        /**
         * Adds a new placeholder name and value for substitution.
         * @return itself.
         */
        @NotNull
        public Invoker setPlaceHolderValue(@NotNull String placeHolderName, @NotNull String value) {
            mPlaceholders.put(placeHolderName, value);
            return this;
        }

        /**
         * Optional behavior of the merging tool can be turned on by setting these Feature.
         */
        public enum Feature {

            /**
             * Keep all intermediary merged files during the merging process. This is particularly
             * useful for debugging/tracing purposes.
             */
            KEEP_INTERMEDIARY_STAGES,

            /**
             * When logging file names, use {@link File#getName()} rather than {@link
             * File#getPath()}
             */
            PRINT_SIMPLE_FILENAMES,

            /**
             * Perform a sweep after all merging activities to remove all fully qualified class
             * names and replace them with the equivalent short version.
             */
            EXTRACT_FQCNS,

            /**
             * Perform a sweep after all merging activities to remove all tools: decorations.
             */
            REMOVE_TOOLS_DECLARATIONS,

            /** Do not perform placeholders replacement. */
            NO_PLACEHOLDER_REPLACEMENT,

            /**
             * Encode unresolved placeholders to be AAPT friendly.
             */
            MAKE_AAPT_SAFE,

            /**
             * Clients will not request the blame history
             */
            SKIP_BLAME,

            /**
             * Clients will only request the merged XML documents, not XML pretty printed documents
             */
            SKIP_XML_STRING,

            /**
             * Add android:testOnly="true" attribute to prevent APK from being uploaded to Play
             * store.
             */
            TEST_ONLY,

            /**
             * Do not perform implicit permission addition.
             */
            NO_IMPLICIT_PERMISSION_ADDITION,

            /** Perform Studio advanced profiling manifest modifications */
            ADVANCED_PROFILING,

            /** Mark this application as a feature split */
            ADD_DYNAMIC_FEATURE_ATTRIBUTES,

            /** Set the android:debuggable flag to the application. */
            DEBUGGABLE,

            /**
             * When there are attribute value conflicts, automatically pick the higher priority
             * value.
             *
             * <p>This is for example used in the IDE when we need to merge a new manifest template
             * into an existing one and we don't want to abort the merge.
             *
             * <p>(This will log a warning.)
             */
            HANDLE_VALUE_CONFLICTS_AUTOMATICALLY,

            /**
             * Adds the AndroidX name of {@link AndroidXConstants#MULTI_DEX_APPLICATION} as
             * application name if none is specified. Used for legacy multidex.
             */
            ADD_ANDROIDX_MULTIDEX_APPLICATION_IF_NO_NAME,

            /**
             * Adds the pre-AndroidX name of {@link AndroidXConstants#MULTI_DEX_APPLICATION} as
             * application name if none is specified. Used for legacy multidex.
             */
            ADD_SUPPORT_MULTIDEX_APPLICATION_IF_NO_NAME,

            /* Disables check for uniqueness of package names in dependencies manifests */
            DISABLE_PACKAGE_NAME_UNIQUENESS_CHECK,

            /** Enforce that dependencies manifests don't have duplicated package names. */
            ENFORCE_UNIQUE_PACKAGE_NAME,

            /** Unsafely disables minSdkVersion check in libraries. */
            DISABLE_MINSDKLIBRARY_CHECK,

            /**
             * Warn if the package attribute is present in the main manifest, or throw an exception
             * if it's present and not equal to the component's namespace.
             *
             * <p>This is used in AGP because users must migrate to the new namespace DSL.
             */
            CHECK_IF_PACKAGE_IN_MAIN_MANIFEST,

            /** Removes target SDK for library manifest */
            DISABLE_STRIP_LIBRARY_TARGET_SDK,

            /**
             * If set, merger will continue merging after any errors, allowing to surface errors in
             * the "merged manifest" editor view.
             */
            KEEP_GOING_AFTER_ERRORS,

            /**
             * Warn if the {@link SdkConstants#ATTR_EXTRACT_NATIVE_LIBS} attribute is set to true in
             * a dependency manifest but not set to true in the merged manifest.
             */
            VALIDATE_EXTRACT_NATIVE_LIBS_FROM_DEPENDENCIES,

            /**
             * Suppresses the warning shown when package attribute is present in the main manifest,
             * and is equal to the component's namespace.
             */
            SUPPRESS_MANIFEST_PACKAGE_WARNING,

            CHECK_INSTANT_FLAG,

            /**
             * Warns instead of throwing an error when the main manifest contains <uses-sdk> for the
             * purpose of minSdkVersion, maxSdkVersion or targetSdkVersion. Starting with AGP 9.0.0
             * this tag will be allowed for the purpose of `tools:overrideLibrary` only.
             */
            USES_SDK_IN_MANIFEST_LENIENT_HANDLING,

            /**
             * When androidTest manifest can have `replace` attributes. AGP merge it with generated
             * manifest triggering false warnings.
             */
            DISABLE_REPLACE_WARNING,

            /**
             * Allows {@code <instrumentation>} elements declared in {@link
             * XmlDocument.Type#LIBRARY} manifests to be merged. By default, library {@code
             * <instrumentation>} elements are dropped with a warning. Used by {@code
             * ProcessTestManifest}'s intermediate merge where the AGP-generated test manifest is
             * passed as a library input.
             */
            ALLOW_INSTRUMENTATION_FROM_LIBRARIES,
        }

        /**
         * Creates a new builder with the mandatory main manifest file.
         *
         * @param mainManifestFile application main manifest file.
         * @param logger the logger interface to use.
         */
        private Invoker(
                @NotNull File mainManifestFile,
                @NotNull ILogger logger,
                @NotNull MergeType mergeType,
                @NotNull XmlDocument.Type documentType) {
            this.mMainManifestFile = Preconditions.checkNotNull(mainManifestFile);
            this.mLogger = logger;
            this.mMergeType = mergeType;
            this.mDocumentType = documentType;
            this.mFeatureName = "";
        }

        /**
         * Sets the file to use to write the merging report. If not called,
         * the merging process will not write a report.
         * @param mergeReport the file to write the report in.
         * @return itself.
         */
        @NotNull
        public Invoker setMergeReportFile(@Nullable File mergeReport) {
            mReportFile = mergeReport;
            return this;
        }

        /**
         * Add one library file manifest, will be added last in the list of library files which will
         * make the parameter the lowest priority library manifest file.
         * @param file the library manifest file to add.
         * @return itself.
         */
        @NotNull
        public Invoker addLibraryManifest(@NotNull File file) {
            return addLibraryManifest(file.getName(), file);
        }

        /**
         * Add one library file manifest, will be added last in the list of library files which will
         * make the parameter the lowest priority library manifest file.
         * @param file the library manifest file to add.
         * @param name the library name.
         * @return itself.
         */
        @NotNull
        public Invoker addLibraryManifest(@NotNull String name, @NotNull File file) {
            if (mMergeType == MergeType.LIBRARY) {
                throw new IllegalStateException(
                  "Cannot add library dependencies manifests when creating a library");
            }
            mLibraryFilesBuilder.add(Pair.of(name, file));
            return this;
        }

        /**
         * Sets manifest providers for this merging activity.
         * @param providers the list of manifest providers.
         * @return itself.
         */
        @NotNull
        public Invoker addManifestProviders(@NotNull Iterable<? extends ManifestProvider> providers) {
            for (ManifestProvider provider : providers) {
                mLibraryFilesBuilder.add(Pair.of(provider.getName(), provider.getManifest()));
            }
            return this;
        }

        /**
         * Add several library file manifests at the end of the list which will make them the lowest
         * priority manifest files. The relative priority between all the files passed as parameters
         * will be respected.
         *
         * @param files library manifest files to add last.
         * @return itself.
         */
        @NotNull
        public Invoker addLibraryManifests(@NotNull File... files) {
            for (File file : files) {
                addLibraryManifest(file);
            }
            return this;
        }

        /**
         * Add a flavor or build type manifest file last in the list.
         * @param file build type or flavor manifest file
         * @return itself.
         */
        @NotNull
        public Invoker addFlavorAndBuildTypeManifest(@NotNull File file) {
            this.mFlavorsAndBuildTypeFiles.add(file);
            return this;
        }

        /**
         * Add several flavor or build type manifest files last in the list. Relative priorities
         * between the passed files as parameters will be respected.
         *
         * @param files build type or flavor manifest files to add.
         * @return itself.
         */
        @NotNull
        public Invoker addFlavorAndBuildTypeManifests(File... files) {
            this.mFlavorsAndBuildTypeFiles.add(files);
            return this;
        }

        /**
         * Sets some optional features for the merge tool.
         *
         * @param features one to many features to set.
         * @return itself.
         */
        @NotNull
        public Invoker withFeatures(Feature...features) {
            mFeaturesBuilder.add(features);
            return this;
        }

        /**
         * Sets a file stream provider which allows the client of the manifest merger to provide
         * arbitrary content lookup for files. <p> NOTE: There should only be one.
         *
         * @param provider the provider to use
         * @return itself.
         */
        @NotNull
        public Invoker withFileStreamProvider(@Nullable FileStreamProvider provider) {
            assert mFileStreamProvider == null || provider == null;
            mFileStreamProvider = provider;
            return this;
        }

        /**
         * Sets a manifest XML document provider which allows the client of the manifest merger to
         * provide manifest DOM Document object lookup for given files.
         *
         * <p>NOTE: There should only be one.
         *
         * @param provider the provider to use
         * @return itself.
         */
        @NotNull
        public Invoker withManifestDocumentProvider(@Nullable ManifestDocumentProvider provider) {
            assert mManifestDocumentProvider == null || provider == null;
            mManifestDocumentProvider = provider;
            return this;
        }

        @NotNull
        public Invoker withProcessCancellationChecker(@NotNull ProcessCancellationChecker checker) {
            assert mProcessCancellationChecker == null;
            mProcessCancellationChecker = checker;
            return this;
        }

        /** Regular expression defining legal feature split name. */
        private static final Pattern FEATURE_NAME_PATTERN =
                Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_]*");

        /**
         * Specify the feature name for feature merging.
         *
         * @param featureName the feature name to use.
         * @return itself.
         */
        @NotNull
        public Invoker setFeatureName(@Nullable String featureName) {
            if (featureName != null) {
                mFeatureName = featureName;
            }
            return this;
        }

        /**
         * Specify the module namespace.
         *
         * @param namespace the namespace, used to create or shorten fully qualified class names. If
         *     specified, this namespace will override the package name in the source manifest.
         * @return itself.
         */
        @NotNull
        public Invoker setNamespace(@NotNull String namespace) {
            mNamespace = namespace;
            return this;
        }

        /**
         * Add several navigation files last in the list. Relative priorities between the passed
         * files as parameters will be respected.
         *
         * @param files the navigation files to add.
         * @return itself.
         */
        @NotNull
        public Invoker addNavigationFiles(@NotNull Iterable<File> files) {
            this.mNavigationFilesBuilder.addAll(files);
            return this;
        }

        /**
         * Add several navigation.json files in the list.
         *
         * @param files the navigation.json files to add.
         * @return itself.
         */
        @NotNull
        public Invoker addNavigationJsons(@NotNull Iterable<File> files) {
            this.mNavigationJsonsBuilder.addAll(files);
            return this;
        }

        /**
         * Specify if the file being merged is an overlay (flavor). If not called, the merging
         * process will assume a master manifest merge. The master manifest needs to have a package
         * and some other mandatory fields like "uses-sdk", etc.
         *
         * @return itself.
         */
        @NotNull
        public Invoker asType(XmlDocument.Type type) {
            mDocumentType = type;
            return this;
        }

        /**
         * Specifies a list of feature modules on which this module will depend. This is only valid
         * for feature manifests.
         *
         * @param names the names of the dynamic features.
         * @return itself.
         */
        public Invoker addDependencyFeatureNames(@NotNull Iterable<String> names) {
            this.mDependencyFeatureNamesBuilder.addAll(names);
            return this;
        }

        /**
         * Add a namespace that is allowed to appear in more than one library.
         *
         * @param namespace the namespace
         * @return itself
         */
        public Invoker addAllowedNonUniqueNamespace(String namespace) {
            this.mAllowedNonUniqueNamespaces.add(namespace);
            return this;
        }

        /**
         * Set the location of the generated locale config to add to the manifest.
         *
         * @param generatedLocaleConfigAttribute the attribute pointing to the generated locale
         *     config.
         * @return itself
         */
        public Invoker setGeneratedLocaleConfigAttribute(String generatedLocaleConfigAttribute) {
            this.mGeneratedLocaleConfigAttribute = generatedLocaleConfigAttribute;
            return this;
        }

        /**
         * Perform the merging and return the result.
         *
         * @return an instance of {@link MergingReport} that will give access to all the logging and
         *     merging records.
         *     <p>This method can be invoked several times and will re-do the file merges.
         * @throws MergeFailureException if the merging cannot be completed successfully.
         */
        @NotNull
        public MergingReport merge() throws MergeFailureException {

            // provide some free placeholders values.
            ImmutableMap<ManifestSystemProperty, Object> systemProperties =
                    mSystemProperties.build();
            if (systemProperties.containsKey(ManifestSystemProperty.Document.PACKAGE)) {
                // if the package is provided, make it available for placeholder replacement.
                mPlaceholders.put(
                        PACKAGE_NAME,
                        systemProperties.get(ManifestSystemProperty.Document.PACKAGE));
                // as well as applicationId since package system property overrides everything
                // but not when output is a library since only the final (application)
                // application Id should be used to replace libraries "applicationId" placeholders.
                if (mMergeType != MergeType.LIBRARY) {
                    mPlaceholders.put(
                            APPLICATION_ID,
                            systemProperties.get(ManifestSystemProperty.Document.PACKAGE));
                }
            }

            FileStreamProvider fileStreamProvider = mFileStreamProvider != null
                    ? mFileStreamProvider : new FileStreamProvider();
            ProcessCancellationChecker processCancellationChecker =
                    mProcessCancellationChecker != null ? mProcessCancellationChecker : () -> {};
            addAllowedNonUniqueNamespace("androidx.test"); // TODO(b/151171905)
            ManifestMerger2 manifestMerger =
                    new ManifestMerger2(
                            mLogger,
                            mMainManifestFile,
                            mLibraryFilesBuilder.build(),
                            mFlavorsAndBuildTypeFiles.build(),
                            mFeaturesBuilder.build(),
                            mPlaceholders.build(),
                            new MapBasedKeyBasedValueResolver<>(systemProperties),
                            mMergeType,
                            mDocumentType,
                            Optional.ofNullable(mReportFile),
                            mFeatureName,
                            mNamespace,
                            fileStreamProvider,
                            mManifestDocumentProvider,
                            processCancellationChecker,
                            mNavigationFilesBuilder.build(),
                            mNavigationJsonsBuilder.build(),
                            mDependencyFeatureNamesBuilder.build(),
                            mAllowedNonUniqueNamespaces.build(),
                            mGeneratedLocaleConfigAttribute);

            return manifestMerger.merge();
        }
    }

    /**
     * Helper class for map based placeholders key value pairs.
     */
    public static class MapBasedKeyBasedValueResolver<T> implements KeyBasedValueResolver<T> {

        private final ImmutableMap<T, Object> keyValues;

        public MapBasedKeyBasedValueResolver(@NotNull Map<T, Object> keyValues) {
            this.keyValues = ImmutableMap.copyOf(keyValues);
        }

        @Nullable
        @Override
        public String getValue(@NotNull T key) {
            Object value = keyValues.get(key);
            return value == null ? null : value.toString();
        }
    }

    private static class ManifestInfo {

        private ManifestInfo(@Nullable String name, File location, XmlDocument.Type type) {
            mName = name;
            mLocation = location;
            mType = type;
        }

        private final @Nullable String mName;
        private final File mLocation;
        private final XmlDocument.Type mType;

        @Nullable
        String getName() {
            return mName;
        }

        File getLocation() {
            return mLocation;
        }

        XmlDocument.Type getType() {
            return mType;
        }
    }

    /**
     * Result of a merge phase: either a request to stop merging and return the report, or the
     * merged document to continue with. The document can be null, for example when there are no
     * overlays.
     */
    private static final class PhaseResult {
        static final PhaseResult STOP = new PhaseResult(true, null);

        final boolean stop;
        @Nullable final XmlDocument document;

        private PhaseResult(boolean stop, @Nullable XmlDocument document) {
            this.stop = stop;
            this.document = document;
        }

        static PhaseResult continueWith(@Nullable XmlDocument document) {
            return new PhaseResult(false, document);
        }
    }

    private static class LoadedManifestInfo extends ManifestInfo {

        @NotNull private final XmlDocument mXmlDocument;

        private LoadedManifestInfo(@NotNull ManifestInfo manifestInfo,
                @NotNull XmlDocument xmlDocument) {
            super(manifestInfo.mName, manifestInfo.mLocation, manifestInfo.mType);
            mXmlDocument = xmlDocument;
        }

        @NotNull
        public XmlDocument getXmlDocument() {
            return mXmlDocument;
        }

        @Nullable
        public String getNamespace() {
            return mXmlDocument.getNamespace();
        }
    }

    /**
     * Implementation of a {@link KeyResolver} capable of resolving all selectors value in the
     * context of the passed libraries to this merging activities.
     */
    public static class SelectorResolver implements KeyResolver<String> {

        private final Map<String, String> mSelectors = new HashMap<>();

        protected void addSelector(String key, String value) {
            mSelectors.put(key, value);
        }

        @Nullable
        @Override
        public String resolve(String key) {
            return mSelectors.get(key);
        }

        @NotNull
        @Override
        public Iterable<String> getKeys() {
            return mSelectors.keySet();
        }
    }

    // a wrapper exception to all sorts of failure exceptions that can be thrown during merging.
    public static class MergeFailureException extends Exception {

        protected MergeFailureException(String msg, Exception cause) {
            super(msg, cause);
        }

        protected MergeFailureException(Exception cause) {
            super(cause);
        }
    }
}
