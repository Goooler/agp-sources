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

import static com.android.manifmerger.ManifestModel.NodeTypes.USES_PERMISSION;
import static com.android.manifmerger.ManifestModel.NodeTypes.USES_SDK;
import static com.android.manifmerger.PlaceholderHandler.KeyBasedValueResolver;
import static com.android.manifmerger.PlaceholderHandler.PACKAGE_NAME;

import com.android.SdkConstants;
import com.android.ide.common.blame.SourceFile;
import com.android.ide.common.blame.SourceFilePosition;
import com.android.ide.common.blame.SourcePosition;
import com.android.ide.common.xml.XmlPrettyPrinter;
import com.android.sdklib.AndroidVersion;
import com.android.sdklib.SdkVersionInfo;
import com.android.utils.Pair;
import com.android.utils.PositionXmlParser;
import com.android.utils.XmlUtils;

import com.google.common.base.Preconditions;
import com.google.common.base.Predicate;
import com.google.common.collect.ImmutableList;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Represents a loaded xml document.
 *
 * <p>Has pointers to the root {@link XmlElement} element and provides services to persist the
 * document to an external format. Also provides abilities to be merged with other {@link
 * XmlDocument} as well as access to the line numbers for all document's xml elements and
 * attributes.
 */
public class XmlDocument {

    private static final String DEFAULT_SDK_VERSION = "1";

    /** Returned by {@link #getApiLevelFromAttribute} for empty or malformed sdk versions. */
    static final int INVALID_SDK_VERSION = -1;

    private static final AtomicLong NEXT_USER_DATA_KEY_ID = new AtomicLong();
    private static final String ORIGIN_FILE_TYPE_USER_DATA_KEY_PREFIX =
            XmlElement.class.getName() + ".originFileType#";
    private static final String EXPLICIT_MERGE_RULE_USER_DATA_KEY_PREFIX =
            XmlElement.class.getName() + ".explicitNonLibraryMergeRule#";
    private static final String WILDCARD_PROCESSES_PERM_USER_DATA_KEY_PREFIX =
            XmlElement.class.getName() + ".wildcardProcessesPermission#";
    private static final String POST_VALIDATION_ONLY_PROCESSES_PERM_USER_DATA_KEY_PREFIX =
            XmlElement.class.getName() + ".postValidationOnlyProcessesPermission#";
    static final String CLONED_SOURCE_POSITION_USER_DATA_KEY =
            XmlElement.class.getName() + ".clonedSourcePosition";

    /**
     * Clones and transforms an XML document.
     *
     * @return a pair of document and flag on whether new document differs from original one.
     */
    @NotNull
    public Pair<Document, Boolean> cloneAndTransform(
            Predicate<Node> transform, Predicate<Node> shouldRemove)
            throws ManifestMerger2.MergeFailureException {
        return DomMergeUtils.cloneAndTransform(getXml(), transform, shouldRemove);
    }

    /**
     * The document type.
     */
    public enum Type {
        /**
         * A manifest overlay as found in the build types and variants.
         */
        OVERLAY,
        /**
         * The main android manifest file.
         */
        MAIN,
        /**
         * A library manifest that is imported in the application.
         */
        LIBRARY
    }

    private final Element mRootElement;
    // this is initialized lazily to avoid unnecessary early parsing.
    @NotNull private final AtomicReference<XmlElement> mRootNode = new AtomicReference<>(null);
    @NotNull
    private final SourceFile mSourceFile;
    @NotNull
    private final KeyResolver<String> mSelectors;

    @NotNull
    private final KeyBasedValueResolver<ManifestSystemProperty>
            mSystemPropertyResolver;

    @NotNull
    private final Type mType;
    @Nullable private final String mNamespace;
    private boolean mIgnoreLibraryInstrumentation;
    @NotNull private final DocumentModel<ManifestModel.NodeTypes> mModel;
    @NotNull private final MergingReport.Builder mReportBuilder;

    // Per-XmlDocument userData key so stored element provenance cannot leak across distinct
    // XmlDocuments sharing or reusing the same underlying DOM Document (e.g. cached library
    // manifests supplied by ManifestDocumentProvider).
    @NotNull
    private final String mOriginFileTypeUserDataKey =
            ORIGIN_FILE_TYPE_USER_DATA_KEY_PREFIX
                    + NEXT_USER_DATA_KEY_ID.getAndIncrement();

    // Per-XmlDocument userData key recording that a MAIN or OVERLAY manifest explicitly declared
    // tools:node="merge" on an element. See XmlElement#hasExplicitNonLibraryMergeRule().
    @NotNull
    private final String mExplicitMergeRuleUserDataKey =
            EXPLICIT_MERGE_RULE_USER_DATA_KEY_PREFIX + NEXT_USER_DATA_KEY_ID.getAndIncrement();

    // Per-XmlDocument userData key marking <deny-permission>/<allow-permission> children of a
    // processless <processes> block so they remain <processes>-wide across multi-overlay merges.
    @NotNull
    private final String mWildcardProcessesPermissionUserDataKey =
            WILDCARD_PROCESSES_PERM_USER_DATA_KEY_PREFIX + NEXT_USER_DATA_KEY_ID.getAndIncrement();

    // Per-XmlDocument userData key marking <processes>-level permission directives retained only
    // for PostValidator validation and removed immediately afterwards.
    @NotNull
    private final String mPostValidationOnlyProcessesPermissionUserDataKey =
            POST_VALIDATION_ONLY_PROCESSES_PERM_USER_DATA_KEY_PREFIX
                    + NEXT_USER_DATA_KEY_ID.getAndIncrement();

    @NotNull public Map<Element, NodeOperationType> originalNodeOperation = new HashMap<>();

    public XmlDocument(
            @NotNull SourceFile sourceLocation,
            @NotNull KeyResolver<String> selectors,
            @NotNull KeyBasedValueResolver<ManifestSystemProperty> systemPropertyResolver,
            @NotNull Element element,
            @NotNull Type type,
            @Nullable String namespace,
            @NotNull DocumentModel<ManifestModel.NodeTypes> model,
            @NotNull MergingReport.Builder reportBuilder) {
        this.mSourceFile = Preconditions.checkNotNull(sourceLocation);
        this.mRootElement = Preconditions.checkNotNull(element);
        this.mSelectors = Preconditions.checkNotNull(selectors);
        this.mSystemPropertyResolver = Preconditions.checkNotNull(systemPropertyResolver);
        this.mType = type;
        this.mNamespace = namespace;
        this.mModel = model;
        this.mReportBuilder = Preconditions.checkNotNull(reportBuilder);
        syncEffectiveProcessPackage();
    }

    @NotNull
    public MergingReport.Builder getReportBuilder() {
        return mReportBuilder;
    }

    @NotNull
    public Type getFileType() {
        return mType;
    }

    @NotNull
    String getOriginFileTypeUserDataKey() {
        return mOriginFileTypeUserDataKey;
    }

    @NotNull
    String getExplicitMergeRuleUserDataKey() {
        return mExplicitMergeRuleUserDataKey;
    }

    @NotNull
    String getWildcardProcessesPermissionUserDataKey() {
        return mWildcardProcessesPermissionUserDataKey;
    }

    @NotNull
    String getPostValidationOnlyProcessesPermissionUserDataKey() {
        return mPostValidationOnlyProcessesPermissionUserDataKey;
    }

    /**
     * Stores concrete {@link ManifestSystemProperty.Document#PACKAGE} override and namespace
     * metadata on {@link #mRootElement} (skipped for {@link Type#LIBRARY} so cached library DOMs
     * remain untouched). {@link ManifestModel#resolveProcessKey} applies {@code override -> DOM
     * package -> namespace} precedence so {@link XmlNode.NodeKey#fromXml}, {@code nodeIdOf}, and
     * {@link XmlElement#getId} share a single source of truth.
     */
    private void syncEffectiveProcessPackage() {
        if (mType == Type.LIBRARY) {
            return;
        }
        ManifestModel.setRootPackageUserData(
                mRootElement,
                ManifestModel.PROCESS_PACKAGE_OVERRIDE_USER_DATA_KEY,
                mSystemPropertyResolver.getValue(ManifestSystemProperty.Document.PACKAGE));
        ManifestModel.setRootPackageUserData(
                mRootElement, ManifestModel.PROCESS_PACKAGE_NAMESPACE_USER_DATA_KEY, mNamespace);
    }

    void setIgnoreLibraryInstrumentation(boolean ignoreLibraryInstrumentation) {
        mIgnoreLibraryInstrumentation = ignoreLibraryInstrumentation;
    }

    boolean isIgnoreLibraryInstrumentation() {
        return mIgnoreLibraryInstrumentation;
    }

    @NotNull
    public DocumentModel<ManifestModel.NodeTypes> getModel() {
        return mModel;
    }

    /**
     * Returns a pretty string representation of this document.
     */
    @NotNull
    public String prettyPrint() {
        return prettyPrint(getXml());
    }

    /** Returns a pretty string representation of this document. */
    @NotNull
    public static String prettyPrint(@NotNull Document document) {
        return XmlPrettyPrinter.prettyPrint(document, false);
    }

    /**
     * merge this higher priority document with a lower priority document.
     *
     * @param lowerPriorityDocument the lower priority document to merge in.
     * @param mergingReportBuilder the merging report to record errors and actions.
     * @param processCancellationChecker checks if the request to merge is cancelled.
     * @return a new merged {@link XmlDocument} or {@link Optional#empty()} if there were errors
     *     during the merging activities.
     */
    @NotNull
    public Optional<XmlDocument> merge(
            @NotNull XmlDocument lowerPriorityDocument,
            @NotNull MergingReport.Builder mergingReportBuilder,
            ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {
        return merge(
                lowerPriorityDocument,
                mergingReportBuilder,
                true /* addImplicitPermissions */,
                false /* disableMinSdkVersionCheck */,
                false /* keepGoingOnErrors */,
                processCancellationChecker);
    }

    /**
     * merge this higher priority document with a lower priority document.
     *
     * @param lowerPriorityDocument the lower priority document to merge in.
     * @param mergingReportBuilder the merging report to record errors and actions.
     * @param addImplicitPermissions whether to perform implicit permission addition.
     * @param processCancellationChecker checks if the request to merge is cancelled.
     * @return a new merged {@link XmlDocument} or {@link Optional#empty()} if there were errors
     *     during the merging activities.
     */
    @NotNull
    public Optional<XmlDocument> merge(
            @NotNull XmlDocument lowerPriorityDocument,
            @NotNull MergingReport.Builder mergingReportBuilder,
            boolean addImplicitPermissions,
            boolean disableMinSdkVersionCheck,
            boolean keepGoingOnErrors,
            ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {
        if (getFileType() == Type.MAIN) {
            mergingReportBuilder.getActionRecorder().recordAddedNodeAction(getRootNode(), false);
        }
        ImmutableList<KeyAndReason> implicitElements =
                getImplicitElementsToAdd(
                        lowerPriorityDocument,
                        mergingReportBuilder,
                        addImplicitPermissions,
                        disableMinSdkVersionCheck);

        getRootNode()
                .mergeWithLowerPriorityNode(
                        lowerPriorityDocument.getRootNode(),
                        mergingReportBuilder,
                        processCancellationChecker);
        addImplicitElements(mergingReportBuilder.getActionRecorder(), implicitElements);

        return mergingReportBuilder.hasErrors() && !keepGoingOnErrors
                ? Optional.empty()
                : Optional.of(this);
    }

    /** Returns a {@link KeyResolver} capable of resolving all selectors types */
    @NotNull
    public KeyResolver<String> getSelectors() {
        return mSelectors;
    }

    /**
     * Returns the {@link KeyBasedValueResolver} capable of resolving all injected
     * {@link ManifestSystemProperty}
     */
    @NotNull
    public KeyBasedValueResolver<ManifestSystemProperty>
            getSystemPropertyResolver() {
        return mSystemPropertyResolver;
    }

    /**
     * Compares this document to another {@link XmlDocument} ignoring all attributes belonging to
     * the {@link SdkConstants#TOOLS_URI} namespace.
     *
     * @param other the other document to compare against.
     * @return a {@link String} describing the differences between the two XML elements or {@link
     *     Optional#empty()} if they are equals.
     */
    @SuppressWarnings("CovariantCompareTo")
    public Optional<String> compareTo(@NotNull XmlDocument other) {
        return getRootNode().compareTo(other.getRootNode());
    }

    /**
     * Returns the position of the specified {@link XmlNode}.
     */
    @NotNull
    static SourcePosition getNodePosition(@NotNull XmlNode node) {
        return getNodePosition(node.getXml());
    }

    /** Returns the position of the specified {@link Node}. */
    @NotNull
    static SourcePosition getNodePosition(@NotNull Node xml) {
        SourcePosition pos = PositionXmlParser.getPosition(xml);
        if (SourcePosition.UNKNOWN.equals(pos)) {
            Object saved = xml.getUserData(CLONED_SOURCE_POSITION_USER_DATA_KEY);
            if (saved instanceof SourcePosition) {
                return (SourcePosition) saved;
            }
            if (xml instanceof Attr && ((Attr) xml).getOwnerElement() != null) {
                saved =
                        ((Attr) xml)
                                .getOwnerElement()
                                .getUserData(CLONED_SOURCE_POSITION_USER_DATA_KEY);
                if (saved instanceof SourcePosition) {
                    return (SourcePosition) saved;
                }
            }
        }
        return pos;
    }

    /**
     * Returns the {@link SourceFile} associated with this XML document.
     * <p>
     * NOTE: You should <b>not</b> read the contents of the file directly; if you need to
     * access the content, use {@link ManifestMerger2#getFileStreamProvider()} instead.
     *
     * @return the source file
     */
    @NotNull
    public SourceFile getSourceFile() {
        return mSourceFile;
    }

    public synchronized void resetRootNode() {
        syncEffectiveProcessPackage();
        if (mRootNode.get() != null) {
            this.mRootNode.set(new XmlElement(mRootElement, this));
        }
    }

    public synchronized XmlElement getRootNode() {
        if (mRootNode.get() == null) {
            this.mRootNode.set(new XmlElement(mRootElement, this));
        }
        return mRootNode.get();
    }

    public Optional<XmlElement> getByTypeAndKey(
            ManifestModel.NodeTypes type,
            @Nullable String keyValue) {

        return getRootNode().getNodeByTypeAndKey(type, keyValue);
    }

    /**
     * Namespace for this android manifest which will be used to resolve partial paths.
     *
     * @return the namespace to do partial class names resolution.
     */
    @Nullable
    public String getNamespace() {
        return mNamespace;
    }

    /**
     * Returns the split name if this manifest file has one.
     *
     * @return the split name or empty string.
     */
    public String getSplitName() {
        return mRootElement.getAttribute("split");
    }

    public Optional<XmlAttribute> getPackage() {
        Optional<XmlAttribute> packageAttribute =
                getRootNode().getAttribute(XmlNode.fromXmlName("package"));
        return packageAttribute.isPresent()
                ? packageAttribute
                : getRootNode().getAttribute(XmlNode.fromNSName(
                        SdkConstants.ANDROID_URI, "android", "package"));
    }

    public Document getXml() {
        return mRootElement.getOwnerDocument();
    }

    /**
     * Returns the minSdk version specified in the uses_sdk element if present or the default value.
     */
    @NotNull
    private String getExplicitMinSdkVersionOrDefault(@NotNull MergingReport.Builder mergingReport) {
        String value = getExplicitMinSdkVersion(mergingReport);
        return value != null ? value : DEFAULT_SDK_VERSION;
    }

    /**
     * Returns the minSdk version for this manifest file. It can be injected from the outer
     * build.gradle or can be expressed in the uses_sdk element (which is now ignored, generates a
     * warning and will be an error in 8.0).
     */
    @NotNull
    public String getMinSdkVersion(@NotNull MergingReport.Builder mergingReport) {
        // check for system properties.
        String injectedMinSdk =
                mSystemPropertyResolver.getValue(ManifestSystemProperty.UsesSdk.MIN_SDK_VERSION);
        if (injectedMinSdk != null) {
            return injectedMinSdk;
        }
        return getExplicitMinSdkVersionOrDefault(mergingReport);
    }

    /**
     * Returns the targetSdk version specified in the uses_sdk element if present in the
     * AndroidManifest.xml file, or null if not explicitly specified.
     *
     * <p>Note that specifying this value in the AndroidManifest.xml file is now ignored, generates
     * a warning and will be an error in 8.0).
     */
    @Nullable
    private String getExplicitTargetSdkVersion(@NotNull MergingReport.Builder mergingReport) {
        return getExplicitVersionAttribute("android:targetSdkVersion", mergingReport);
    }

    /**
     * Returns the maxSdk version specified in the uses_sdk element if present in the
     * AndroidManifest.xml file, or null if not explicitly specified.
     *
     * <p>Note that specifying this value in the AndroidManifest.xml file is now ignored, generates
     * a warning and will be an error in 8.0).
     */
    @Nullable
    private String getExplicitMaxSdkVersion(@NotNull MergingReport.Builder mergingReport) {
        return getExplicitVersionAttribute("android:maxSdkVersion", mergingReport);
    }

    /**
     * Returns the minSdk version specified in the uses_sdk element if present in the
     * AndroidManifest.xml file, or null if not explicitly specified.
     *
     * <p>Note that specifying this value in the AndroidManifest.xml file is now ignored, generates
     * a warning and will be an error in 8.0).
     */
    @Nullable
    private String getExplicitMinSdkVersion(@NotNull MergingReport.Builder mergingReport) {
        return getExplicitVersionAttribute("android:minSdkVersion", mergingReport);
    }

    /**
     * Returns a version attribute from the uses-sdk xml element.
     *
     * @param attributeName the attribute name
     * @return the value or null if not specified.
     */
    private String getExplicitVersionAttribute(
            String attributeName, @NotNull MergingReport.Builder mergingReport) {
        Optional<XmlElement> usesSdk = getByTypeAndKey(USES_SDK, null);
        if (usesSdk.isPresent()) {
            Optional<XmlAttribute> specifiedVersion =
                    usesSdk.get().getAttribute(XmlNode.fromXmlName(attributeName));
            if (specifiedVersion.isPresent()) {
                String stringValue = specifiedVersion.get().getValue();
                if (getApiLevelFromAttribute(stringValue) == INVALID_SDK_VERSION) {
                    String message =
                            String.format(
                                    "Invalid value for attribute:%1$s, value:%2$s",
                                    attributeName, stringValue);
                    mergingReport.addMessage(
                            usesSdk.get(), MergingReport.Record.Severity.ERROR, message);
                }
                return stringValue;
            }
        }
        return null;
    }

    /**
     * Returns the targetSdk version specified in the uses_sdk element if present or the default
     * value.
     */
    @NotNull
    private String getRawTargetSdkVersion(@NotNull MergingReport.Builder mergingReport) {
        String explicitTargetSdkVersion = getExplicitTargetSdkVersion(mergingReport);
        if (explicitTargetSdkVersion != null) {
            return explicitTargetSdkVersion;
        }
        return getExplicitMinSdkVersionOrDefault(mergingReport);
    }

    /**
     * Returns the targetSdk version for this manifest file. It can be injected from the outer
     * build.gradle or can be expressed in the uses_sdk element.
     */
    @NotNull
    public String getTargetSdkVersion(@NotNull MergingReport.Builder mergingReport) {

        // check for system properties.
        String injectedTargetVersion =
                mSystemPropertyResolver.getValue(ManifestSystemProperty.UsesSdk.TARGET_SDK_VERSION);
        if (injectedTargetVersion != null) {
            return injectedTargetVersion;
        }
        return getRawTargetSdkVersion(mergingReport);
    }

    /**
     * Returns the maxSdkVersion version for this manifest file. It can be injected from the outer
     * build.gradle or can be expressed in the uses_sdk element.
     */
    @Nullable
    public String getMaxSdkVersion(@NotNull MergingReport.Builder mergingReport) {

        // check for system properties.
        String injectedMaxVersion =
                mSystemPropertyResolver.getValue(ManifestSystemProperty.UsesSdk.MAX_SDK_VERSION);
        if (injectedMaxVersion != null) {
            return injectedMaxVersion;
        }
        return getExplicitMaxSdkVersion(mergingReport);
    }

    boolean checkTopLevelDeclarations(
            Map<String, Object> placeHolderValues,
            MergingReport.Builder mergingReportBuilder,
            XmlDocument.Type documentType,
            Boolean handleUsesSdkInManifestLeniently) {
        // first do we have a package declaration in the main manifest ?
        Optional<XmlAttribute> mainPackageAttribute = getPackage();
        if (!placeHolderValues.containsKey(PACKAGE_NAME)
                && documentType != XmlDocument.Type.OVERLAY
                && !mainPackageAttribute.isPresent()) {
            mergingReportBuilder.addMessage(
                    getSourceFile(),
                    MergingReport.Record.Severity.ERROR,
                    String.format(
                            "Main AndroidManifest.xml at %1$s manifest:package attribute "
                                    + "is not declared",
                            getSourceFile().print(true)));
            return false;
        }

        Optional<XmlElement> usesSdk = getByTypeAndKey(ManifestModel.NodeTypes.USES_SDK, null);
        if (usesSdk.isEmpty()) {
            return true;
        } else if (handleUsesSdkInManifestLeniently) {
            // the version from uses-sdk is ignored, issue a warning if is a different version than
            // the injected one as it would lead to confusion.
            verifyVersion(
                    usesSdk.get(),
                    () -> getExplicitMinSdkVersion(mergingReportBuilder),
                    () -> getMinSdkVersion(mergingReportBuilder),
                    "minSdkVersion",
                    mergingReportBuilder);

            verifyVersion(
                    usesSdk.get(),
                    () -> getExplicitTargetSdkVersion(mergingReportBuilder),
                    () -> getTargetSdkVersion(mergingReportBuilder),
                    "targetSdkVersion",
                    mergingReportBuilder);

            verifyVersion(
                    usesSdk.get(),
                    () -> getExplicitMaxSdkVersion(mergingReportBuilder),
                    () -> getMaxSdkVersion(mergingReportBuilder),
                    "maxSdkVersion",
                    mergingReportBuilder);
            return true;
        } else {
            XmlElement usesSdkElement = usesSdk.get();
            List<String> attributesUsed =
                    usesSdkElement.getAttributes().stream()
                            .map(item -> item.getName().getLocalName())
                            .collect(Collectors.toList());
            List<String> deprecatedAttributes =
                    Arrays.asList("targetSdkVersion", "minSdkVersion", "maxSdkVersion");
            List<String> usedDeprecatedAttributes =
                    deprecatedAttributes.stream()
                            .filter(attributesUsed::contains)
                            .collect(Collectors.toList());
            if (!usedDeprecatedAttributes.isEmpty()) {
                String error =
                        "The <uses-sdk> tag was detected in your main AndroidManifest.xml file."
                            + " While its use is still permitted for specifying"
                            + " tools:overrideLibrary, it is no longer allowed for controlling SDK"
                            + " versions (e.g., "
                                + String.join(", ", usedDeprecatedAttributes)
                                + "). "
                                + "Starting with Android Gradle Plugin 9.0.0, "
                                + "these attributes have been deprecated within the manifest.\n\n"
                                + "To fix: "
                                + (usedDeprecatedAttributes.size() == attributesUsed.size()
                                        ? "Remove <uses-sdk> from your AndroidManifest.xml."
                                        : "Remove "
                                                + String.join(", ", usedDeprecatedAttributes)
                                                + " from your AndroidManifest.xml.");
                mergingReportBuilder.addMessage(
                        new SourceFilePosition(getSourceFile(), usesSdk.get().getPosition()),
                        MergingReport.Record.Severity.ERROR,
                        error);
                return false;
            }
        }
        return true;
    }

    private void verifyVersion(
            XmlElement usesSdk,
            Supplier<String> rawValueSupplier,
            Supplier<String> usedValueSupplier,
            String propertyName,
            MergingReport.Builder mergingReportBuilder) {
        String rawValue = rawValueSupplier.get();
        if (rawValue != null) {
            String usedValue = usedValueSupplier.get();
            if (!rawValue.equals(usedValue)) {
                String warning =
                        String.format(
                                "uses-sdk:%1$s value (%2$s) specified in the manifest file is"
                                    + " ignored. It is overridden by the value declared in the DSL"
                                    + " or the variant API, or 1 if not declared/present. Current"
                                    + " value is (%3$s).",
                                propertyName, rawValue, usedValue);
                mergingReportBuilder.addMessage(
                        new SourceFilePosition(getSourceFile(), usesSdk.getPosition()),
                        MergingReport.Record.Severity.WARNING,
                        warning);
            }
        }
    }

    /**
     * Decodes a sdk version from either its decimal representation or from a platform code name.
     *
     * <p>Callers must handle {@link #INVALID_SDK_VERSION}; it is not a valid API level and must
     * not be compared against other API levels.
     *
     * @param attributeVersion the sdk version attribute as specified by users.
     * @return the integer representation of the platform level, or {@link #INVALID_SDK_VERSION} if
     *     the attribute value is empty or is not a valid number. Unrecognized code names are
     *     treated as a platform newer than any known one.
     */
    static int getApiLevelFromAttribute(@NotNull String attributeVersion) {
        if (attributeVersion.isEmpty()) {
            return INVALID_SDK_VERSION;
        }
        if (Character.isDigit(attributeVersion.charAt(0))) {
            try {
                return AndroidVersion.fromString(attributeVersion)
                        .getAndroidApiLevel()
                        .getMajorVersion();
            } catch (IllegalArgumentException e) {
                return INVALID_SDK_VERSION;
            }
        }
        return SdkVersionInfo.getApiByPreviewName(attributeVersion, true);
    }

    private void addImplicitElements(
            ActionRecorder actionRecorder, ImmutableList<KeyAndReason> implicitElements) {
        implicitElements.forEach(
                implicitElement -> {
                    addIfAbsent(
                            actionRecorder, implicitElement.getKey(), implicitElement.getReason());
                });
    }

    /**
     * Compute and get all implicit elements from the passed lower priority document that are
     * required in the target SDK.
     */
    private ImmutableList<KeyAndReason> getImplicitElementsToAdd(
            @NotNull XmlDocument lowerPriorityDocument,
            @NotNull MergingReport.Builder mergingReport,
            boolean addImplicitPermissions,
            boolean disableMinSdkVersionCheck) {
        var implicitElementKeys = new ImmutableList.Builder<KeyAndReason>();
        // if this document is an overlay, tolerate the absence of uses-sdk and do not
        // assume implicit minimum versions.
        Optional<XmlElement> usesSdk = getByTypeAndKey(USES_SDK, null);
        if (mType == Type.OVERLAY && usesSdk.isEmpty()) {
            return implicitElementKeys.build();
        }

        // check that the uses-sdk element does not have any tools:node instruction.
        if (usesSdk.isPresent()) {
            XmlElement usesSdkElement = usesSdk.get();
            if (usesSdkElement.getOperationType() != NodeOperationType.MERGE) {
                mergingReport
                        .addMessage(
                                new SourceFilePosition(
                                        getSourceFile(),
                                        usesSdkElement.getPosition()),
                                MergingReport.Record.Severity.ERROR,
                                "uses-sdk element cannot have a \"tools:node\" attribute");
                return implicitElementKeys.build();
            }
        }
        int thisTargetSdk = getApiLevelFromAttribute(getTargetSdkVersion(mergingReport));

        // when we are importing a library, we should never use the build.gradle injected
        // values (only valid for overlay, main manifest) so use the raw versions coming from
        // the AndroidManifest.xml
        int libraryTargetSdk =
                getApiLevelFromAttribute(
                        lowerPriorityDocument.getFileType() == Type.LIBRARY
                                ? lowerPriorityDocument.getRawTargetSdkVersion(mergingReport)
                                : lowerPriorityDocument.getTargetSdkVersion(mergingReport));

        if (thisTargetSdk == INVALID_SDK_VERSION || libraryTargetSdk == INVALID_SDK_VERSION) {
            return implicitElementKeys.build();
        }

        // if library is using a code name rather than an API level, make sure this document target
        // sdk version is using the same code name.
        String libraryTargetSdkVersion = lowerPriorityDocument.getTargetSdkVersion(mergingReport);
        if (!Character.isDigit(libraryTargetSdkVersion.charAt(0))) {
            // this is a code name, ensure this document uses the same code name, unless the
            // targetSdkVersion is not explicitly specified by the library... in that case, there's
            // no need to check here because we'll be doing a similar check for the minSdkVersion.
            if (!libraryTargetSdkVersion.equals(getTargetSdkVersion(mergingReport))
                    && lowerPriorityDocument.getExplicitTargetSdkVersion(mergingReport) != null) {
                mergingReport.addMessage(
                        getSourceFile(),
                        MergingReport.Record.Severity.ERROR,
                        String.format(
                                "uses-sdk:targetSdkVersion %1$s cannot be different than version "
                                        + "%2$s declared in library %3$s",
                                getTargetSdkVersion(mergingReport),
                                libraryTargetSdkVersion,
                                lowerPriorityDocument.getSourceFile().print(false)));
                return implicitElementKeys.build();
            }
        }
        // Reading a manifest attribute records an invalid value via getExplicitVersionAttribute(),
        // and build overrides are validated by ManifestMerger2.performSystemPropertiesInjection().
        // Read both before the || below so an invalid thisMinSdkVersion does not suppress
        // reporting an invalid libraryMinSdkVersion. Bail out before the code name and version
        // comparisons, which would otherwise crash on an empty value or compare against
        // INVALID_SDK_VERSION. As with an invalid targetSdkVersion above, this also skips adding
        // implicit elements (e.g. permissions) for this library; the merge fails anyway, but with
        // KEEP_GOING_AFTER_ERRORS the merged document will not contain them.
        String thisMinSdkVersion = getMinSdkVersion(mergingReport);
        String libraryMinSdkVersion =
                lowerPriorityDocument.getExplicitMinSdkVersionOrDefault(mergingReport);
        int thisMinSdk = getApiLevelFromAttribute(thisMinSdkVersion);
        int libraryMinSdk = getApiLevelFromAttribute(libraryMinSdkVersion);
        if (thisMinSdk == INVALID_SDK_VERSION || libraryMinSdk == INVALID_SDK_VERSION) {
            return implicitElementKeys.build();
        }

        // same for minSdkVersion, if the library is using a code name, the application must
        // also be using the same code name.
        if (!Character.isDigit(libraryMinSdkVersion.charAt(0))) {
            // this is a code name, ensure this document uses the same code name.
            if (!libraryMinSdkVersion.equals(thisMinSdkVersion)) {
                mergingReport.addMessage(
                        getSourceFile(),
                        MergingReport.Record.Severity.ERROR,
                        String.format(
                                "uses-sdk:minSdkVersion %1$s cannot be different than version "
                                        + "%2$s declared in library %3$s",
                                thisMinSdkVersion,
                                libraryMinSdkVersion,
                                lowerPriorityDocument.getSourceFile().print(false)));
                return implicitElementKeys.build();
            }
        }

        if (!disableMinSdkVersionCheck
                && !checkUsesSdkMinVersion(lowerPriorityDocument, thisMinSdk, libraryMinSdk)) {
            String error =
                    String.format(
                            "uses-sdk:minSdkVersion %1$s cannot be smaller than version %2$s"
                                + " declared in library %3$s as the library might be using APIs not"
                                + " available in %1$s\n"
                                + "\tSuggestion: use a compatible library with a minSdk of at most"
                                + " %1$s,\n"
                                + "\t\tor increase this project's minSdk version to at least"
                                + " %2$s,\n"
                                + "\t\tor use tools:overrideLibrary=\"%4$s\" to force usage (may"
                                + " lead to runtime failures)",
                            thisMinSdkVersion,
                            libraryMinSdkVersion,
                            lowerPriorityDocument.getSourceFile().print(false),
                            lowerPriorityDocument.getNamespace());
            if (usesSdk.isPresent()) {
                mergingReport.addMessage(
                        new SourceFilePosition(getSourceFile(), usesSdk.get().getPosition()),
                        MergingReport.Record.Severity.ERROR,
                        error);
            } else {
                mergingReport.addMessage(
                        getSourceFile(), MergingReport.Record.Severity.ERROR, error);
            }
            return implicitElementKeys.build();
        }

        // if the merged document target SDK is equal or smaller than the library's, nothing to do.
        if (thisTargetSdk <= libraryTargetSdk) {
            return implicitElementKeys.build();
        }

        // There is no need to add any implied permissions when targeting an old runtime.
        if (thisTargetSdk < 4) {
            return implicitElementKeys.build();
        }

        if (!addImplicitPermissions) {
            return implicitElementKeys.build();
        }

        boolean hasWriteToExternalStoragePermission =
                lowerPriorityDocument.getByTypeAndKey(
                        USES_PERMISSION, permission("WRITE_EXTERNAL_STORAGE")).isPresent();

        if (libraryTargetSdk < 4) {
            implicitElementKeys.add(
                    KeyAndReason.of(
                            permission("WRITE_EXTERNAL_STORAGE"),
                            lowerPriorityDocument.getNamespace() + " has a targetSdkVersion < 4"));

            hasWriteToExternalStoragePermission = true;

            implicitElementKeys.add(
                    KeyAndReason.of(
                            permission("READ_PHONE_STATE"),
                            lowerPriorityDocument.getNamespace() + " has a targetSdkVersion < 4"));
        }

        // If the application has requested WRITE_EXTERNAL_STORAGE, we will
        // force them to always take READ_EXTERNAL_STORAGE as well.  We always
        // do this (regardless of target API version) because we can't have
        // an app with write permission but not read permission.
        if (hasWriteToExternalStoragePermission) {
            implicitElementKeys.add(
                    KeyAndReason.of(
                            permission("READ_EXTERNAL_STORAGE"),
                            lowerPriorityDocument.getNamespace()
                                    + " requested WRITE_EXTERNAL_STORAGE"));
        }

        // Pre-JellyBean call log permission compatibility.
        if (thisTargetSdk >= 16 && libraryTargetSdk < 16) {
            if (lowerPriorityDocument.getByTypeAndKey(
                    USES_PERMISSION, permission("READ_CONTACTS")).isPresent()) {
                implicitElementKeys.add(
                        KeyAndReason.of(
                                permission("READ_CALL_LOG"),
                                lowerPriorityDocument.getNamespace()
                                        + " has targetSdkVersion < 16 and requested"
                                        + " READ_CONTACTS"));
            }
            if (lowerPriorityDocument.getByTypeAndKey(
                    USES_PERMISSION, permission("WRITE_CONTACTS")).isPresent()) {
                implicitElementKeys.add(
                        KeyAndReason.of(
                                permission("WRITE_CALL_LOG"),
                                lowerPriorityDocument.getNamespace()
                                        + " has targetSdkVersion < 16 and requested"
                                        + " WRITE_CONTACTS"));
            }
        }
        return implicitElementKeys.build();
    }

    /**
     * Returns true if the minSdkVersion of the application and the library are compatible, false
     * otherwise.
     */
    private boolean checkUsesSdkMinVersion(
            @NotNull XmlDocument lowerPriorityDocument, int thisMinSdk, int libraryMinSdk) {

        // the merged document minSdk cannot be lower than a library
        if (thisMinSdk < libraryMinSdk) {

            // check if this higher priority document has any tools instructions for the node
            Optional<XmlElement> xmlElementOptional = getByTypeAndKey(USES_SDK, null);
            if (!xmlElementOptional.isPresent()) {
                return false;
            }
            XmlElement xmlElement = xmlElementOptional.get();

            // if we find a selector that applies to this library. the users wants to explicitly
            // allow this higher version library to be allowed.
            for (OverrideLibrarySelector selector :
                    xmlElement.getOverrideUsesSdkLibrarySelectors()) {
                if (selector.appliesTo(lowerPriorityDocument.getRootNode())) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    @NotNull
    private static String permission(String permissionName) {
        return "android.permission." + permissionName;
    }

    /**
     * Adds a new element of type nodeType with a specific keyValue if the element is absent in this
     * document.
     *
     * @param actionRecorder to records creation actions.
     * @param keyValue the optional key for the element.
     */
    private final void addIfAbsent(
            @NotNull ActionRecorder actionRecorder,
            @Nullable String keyValue,
            @Nullable String reason) {

        Optional<XmlElement> xmlElementOptional =
                getByTypeAndKey(ManifestModel.NodeTypes.USES_PERMISSION, keyValue);
        if (xmlElementOptional.isPresent()) {
            return;
        }
        Element elementNS =
                getXml().createElement(mModel.toXmlName(ManifestModel.NodeTypes.USES_PERMISSION));

        ImmutableList<String> keyAttributesNames =
                ManifestModel.NodeTypes.USES_PERMISSION
                        .getNodeKeyResolver()
                        .getKeyAttributesNames();
        if (keyAttributesNames.size() == 1) {
            elementNS.setAttributeNS(
                    SdkConstants.ANDROID_URI, "android:" + keyAttributesNames.get(0), keyValue);
        }

        // record creation.
        XmlElement xmlElement = new XmlElement(elementNS, this);
        actionRecorder.recordImpliedNodeAction(xmlElement, reason);

        getRootNode().appendChild(elementNS);
    }

    /**
     * Removes the android namespace from all nodes.
     */
    public void clearNodeNamespaces() {
        if (clearNodeNamespaces(getRootNode().getXml())) {
            resetRootNode();
        }
    }

    /**
     * Removes the android namespace from an element recursively.
     *
     * @param element the element
     */
    private boolean clearNodeNamespaces(Element element) {
        boolean nodeRenamed = false;
        String androidPrefix = XmlUtils.lookupNamespacePrefix(element, SdkConstants.ANDROID_URI);

        String name = element.getNodeName();
        int colonIdx = name.indexOf(':');
        if (colonIdx != -1) {
            String prefix = name.substring(0, colonIdx);
            if (prefix.equals(androidPrefix)) {
                String newName = name.substring(colonIdx + 1);
                getXml().renameNode(element, null, newName);
                nodeRenamed = true;
            }
        }

        NodeList childrenNodeList = element.getChildNodes();
        for (int i = 0; i < childrenNodeList.getLength(); i++) {
            Node n = childrenNodeList.item(i);
            if (n instanceof Element) {
                nodeRenamed = nodeRenamed || clearNodeNamespaces((Element) n);
            }
        }
        return nodeRenamed;
    }
}
