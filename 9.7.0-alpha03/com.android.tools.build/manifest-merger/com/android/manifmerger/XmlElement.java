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

import static com.android.manifmerger.FeatureFlag.NAMESPACE_URI;
import static com.android.manifmerger.FeatureFlag.QUALIFIED_ATTRIBUTE_NAME;
import static com.android.manifmerger.XmlElementMergeMapperKt.mapMergingElements;

import com.android.SdkConstants;
import com.android.ide.common.blame.SourceFile;
import com.android.ide.common.blame.SourcePosition;
import com.android.utils.ILogger;
import com.android.utils.SdkUtils;
import com.android.utils.XmlUtils;

import com.google.common.base.Joiner;
import com.google.common.base.Preconditions;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.w3c.dom.Attr;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.w3c.dom.Text;
import org.w3c.dom.UserDataHandler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Xml {@link Element} which is mergeable.
 *
 * <p>A mergeable element can contains 3 types of children :
 *
 * <ul>
 *   <li>a child element, which itself may or may not be mergeable.
 *   <li>xml attributes which are related to the element.
 *   <li>tools oriented attributes to trigger specific behaviors from the merging tool
 * </ul>
 *
 * The two main responsibilities of this class is to be capable of comparing itself against another
 * instance of the same type as well as providing XML element merging capabilities.
 */
public class XmlElement extends OrphanXmlElement {

    static final ImmutableSet<String> ATTRIBUTE_OPERATION_CONSTANT_NAMES =
            Arrays.stream(AttributeOperationType.values())
                    .map(Enum::name)
                    .collect(ImmutableSet.toImmutableSet());

    // Android application component node types. See isAppOwnedComponent().
    static final ImmutableSet<ManifestModel.NodeTypes> APP_OWNED_COMPONENT_NODE_TYPES =
            Sets.immutableEnumSet(
                    ManifestModel.NodeTypes.ACTIVITY,
                    ManifestModel.NodeTypes.ACTIVITY_ALIAS,
                    ManifestModel.NodeTypes.SERVICE,
                    ManifestModel.NodeTypes.RECEIVER,
                    ManifestModel.NodeTypes.PROVIDER);

    static final UserDataHandler COPYING_USER_DATA_HANDLER =
            new UserDataHandler() {
                @Override
                public void handle(short operation, String key, Object data, Node src, Node dst) {
                    if (dst != null
                            && (operation == NODE_CLONED
                                    || operation == NODE_RENAMED
                                    || operation == NODE_ADOPTED)) {
                        dst.setUserData(key, data, this);
                    }
                }
            };

    @NotNull private final XmlDocument mDocument;

    // Origin file type of the document this element was authored in. Stored on the underlying DOM
    // Element via a per-XmlDocument userData key only when it differs from the owning document's
    // file type (or parent's origin), so it survives cloneNode(), renameNode(), and
    // XmlDocument.resetRootNode() without mutating read-only cached DOMs or leaking across
    // XmlDocuments.
    @NotNull private final XmlDocument.Type mOriginFileType;

    @NotNull private ElementOperationsAndMergeRuleMarkers mSelectorsAndMergeRuleMarkers;

    // list of non tools related attributes.
    @NotNull private ImmutableList<XmlAttribute> mAttributes;

    // list of mergeable children elements.
    @NotNull private Map<Element, XmlElement> mMergeableChildren = new LinkedHashMap();

    public XmlElement(@NotNull Element xml, @NotNull XmlDocument document) {
        this(xml, document, document.getFileType(), false);
    }

    XmlElement(
            @NotNull Element xml,
            @NotNull XmlDocument document,
            @NotNull XmlDocument.Type defaultOriginFileType) {
        this(xml, document, defaultOriginFileType, false);
    }

    private XmlElement(
            @NotNull Element xml,
            @NotNull XmlDocument document,
            @NotNull XmlDocument.Type defaultOriginFileType,
            boolean forceStoreOrigin) {
        super(xml, document.getModel());

        mDocument = Preconditions.checkNotNull(document);
        XmlDocument.Type storedOrigin = getStoredOriginFileType(xml, mDocument);
        mOriginFileType =
                storedOrigin != null
                        ? storedOrigin
                        : Preconditions.checkNotNull(defaultOriginFileType);
        if (storedOrigin == null
                && (forceStoreOrigin || mOriginFileType != mDocument.getFileType())) {
            xml.setUserData(
                    mDocument.getOriginFileTypeUserDataKey(),
                    mOriginFileType,
                    COPYING_USER_DATA_HANDLER);
        }
        NamedNodeMap namedNodeMap = getXml().getAttributes();
        mSelectorsAndMergeRuleMarkers = extractOperationAndSelectors(namedNodeMap);
        if (mOriginFileType != XmlDocument.Type.LIBRARY
                && getXml().getUserData(mDocument.getExplicitMergeRuleUserDataKey()) == null) {
            setExplicitNonLibraryMergeRule(
                    mSelectorsAndMergeRuleMarkers.getNodeOperationType()
                            == NodeOperationType.MERGE);
        }
        mAttributes = buildXmlAttributes(namedNodeMap);
        mMergeableChildren = initMergeableChildren();
    }

    @Override
    @Nullable
    public String getKey() {
        // When a lower-priority tools:node="removeAll" is propagated onto a surviving element,
        // the DOM attribute reads remove_all while originalNodeOperation holds its real operation.
        if ((isA(ManifestModel.NodeTypes.PROCESS) || isA(ManifestModel.NodeTypes.MEMORY_BUDGET))
                && mDocument.originalNodeOperation.containsKey(getXml())
                && getEffectiveOperationType(this) != NodeOperationType.REMOVE_ALL) {
            return isA(ManifestModel.NodeTypes.PROCESS)
                    ? ManifestModel.resolveProcessKey(getXml())
                    : ManifestModel.MemoryBudgetSelector.fromElement(getXml()).toKey();
        }
        return super.getKey();
    }

    @Override
    @NotNull
    public NodeKey getId() {
        if (isA(ManifestModel.NodeTypes.PROCESS) || isA(ManifestModel.NodeTypes.MEMORY_BUDGET)) {
            return NodeKeys.nodeIdOf(getXml(), getKey());
        }
        return super.getId();
    }

    /**
     * Inspect all child elements to find the first node of given type
     *
     * @param nodeType nodeType of the child.
     * @return First child of given nodeType or {@code Optional.empty()} if no child of this type.
     */
    @NotNull
    private Optional<XmlElement> getFirstChildElementOfType(ManifestModel.NodeTypes nodeType) {
        for (XmlElement childElement : getMergeableElements()) {
            if (childElement.getType().equals(nodeType)) {
                return Optional.of(childElement);
            }
        }
        return Optional.empty();
    }

    /**
     * Applies the provided consumer on the first child element of the provided node type
     *
     * @param nodeType
     * @param nodeConsumer
     */
    public void applyToFirstChildElementOfType(
            @NotNull ManifestModel.NodeTypes nodeType, Consumer<XmlElement> nodeConsumer) {
        Optional<XmlElement> childElementByType = getFirstChildElementOfType(nodeType);
        childElementByType.ifPresent(nodeConsumer);
    }

    /**
     * Check whether this element or any of its descendants have an attribute with the given
     * namespace
     *
     * @param prefix the namespace prefix under consideration
     * @return true if element or any of its descendants have an attribute with the given namespace,
     *     false otherwise.
     */
    public boolean elementUsesNamespacePrefix(@NotNull String prefix) {
        return elementUsesNamespacePrefix(getXml(), prefix);
    }

    /**
     * Check whether element or any of its descendants have an attribute with the given namespace
     *
     * @param element the element under consideration
     * @param prefix the namespace prefix under consideration
     * @return true if element or any of its descendants have an attribute with the given namespace,
     *     false otherwise.
     */
    private static boolean elementUsesNamespacePrefix(
            @NotNull Element element, @NotNull String prefix) {
        NamedNodeMap namedNodeMap = element.getAttributes();
        for (int i = 0; i < namedNodeMap.getLength(); i++) {
            Node attribute = namedNodeMap.item(i);
            if (prefix.equals(attribute.getPrefix())) {
                return true;
            }
        }
        NodeList childNodes = element.getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node childNode = childNodes.item(i);
            if (childNode instanceof Element) {
                if (elementUsesNamespacePrefix((Element) childNode, prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Inspect the provided attributes({@code namedNodeMap}) and extract both node and attribute
     * operations along with the merge rule markers that help with resolving merge conflict during
     * manifest merger.
     *
     * @param namedNodeMap Attributes on wrapped DOM element.
     * @return Node/Attribute operations and merge rule markers for this element
     */
    @NotNull
    private ElementOperationsAndMergeRuleMarkers extractOperationAndSelectors(
            NamedNodeMap namedNodeMap) {
        Selector selector = null;
        List<OverrideLibrarySelector> overrideUsesSdkLibrarySelectors = ImmutableList.of();

        ImmutableMap.Builder<NodeName, AttributeOperationType> attributeOperationTypeBuilder =
                ImmutableMap.builder();
        NodeOperationType lastNodeOperationType = null;
        for (int i = 0; i < namedNodeMap.getLength(); i++) {
            Node attribute = namedNodeMap.item(i);
            if (SdkConstants.TOOLS_URI.equals(attribute.getNamespaceURI())) {
                String instruction = attribute.getLocalName();
                if (instruction.equals(NodeOperationType.NODE_LOCAL_NAME)) {
                    // should we flag an error when there are more than one operation type on a node
                    // ?
                    try {
                        lastNodeOperationType =
                                NodeOperationType.valueOf(
                                        SdkUtils.camelCaseToConstantName(attribute.getNodeValue()));
                    } catch (IllegalArgumentException e) {
                        mDocument
                                .getReportBuilder()
                                .addMessage(
                                        getSourceFilePosition(),
                                        MergingReport.Record.Severity.ERROR,
                                        String.format(
                                                "Invalid instruction '%1$s', "
                                                        + "valid instructions are : %2$s",
                                                attribute.getNodeValue(),
                                                Joiner.on(',').join(NodeOperationType.values())));
                    }
                } else if (instruction.equals(
                        NodeOperationType.REQUIRED_BY_PRIVACY_SANDBOX_SDK_ATTRIBUTE_NAME)) {
                    continue;
                } else if (instruction.equals(Selector.SELECTOR_LOCAL_NAME)) {
                    selector = new Selector(attribute.getNodeValue());
                } else if (instruction.equals(NodeOperationType.OVERRIDE_USES_SDK)) {
                    String nodeValue = attribute.getNodeValue();
                    ImmutableList.Builder<OverrideLibrarySelector> builder =
                            ImmutableList.builder();
                    for (String selectorValue : Splitter.on(',').split(nodeValue)) {
                        builder.add(new OverrideLibrarySelector(selectorValue.trim()));
                    }
                    overrideUsesSdkLibrarySelectors = builder.build();
                } else {
                    AttributeOperationType attributeOperationType;
                    try {
                        attributeOperationType =
                                AttributeOperationType.valueOf(
                                        SdkUtils.xmlNameToConstantName(instruction));
                    } catch (IllegalArgumentException e) {
                        try {
                            // is this another tool's operation type that we do not care about.
                            OtherOperationType.valueOf(instruction.toLowerCase(Locale.ROOT));
                            continue;
                        } catch (IllegalArgumentException e1) {

                            String errorMessage =
                                    String.format(
                                            "Invalid instruction '%1$s', "
                                                    + "valid instructions are : %2$s",
                                            instruction,
                                            Joiner.on(',').join(AttributeOperationType.values()));
                            mDocument
                                    .getReportBuilder()
                                    .addMessage(
                                            getSourceFilePosition(),
                                            MergingReport.Record.Severity.ERROR,
                                            errorMessage);
                            continue;
                        }
                    }
                    for (String attributeName : Splitter.on(',').trimResults()
                            .split(attribute.getNodeValue())) {
                        if (attributeName.indexOf(XmlUtils.NS_SEPARATOR) == -1) {
                            String toolsPrefix = XmlUtils
                                    .lookupNamespacePrefix(getXml(), SdkConstants.TOOLS_URI,
                                            SdkConstants.ANDROID_NS_NAME, false);
                            // automatically provide the prefix.
                            attributeName = toolsPrefix + XmlUtils.NS_SEPARATOR + attributeName;
                        }
                        NodeName nodeName = XmlNode.fromXmlName(attributeName);
                        attributeOperationTypeBuilder.put(nodeName, attributeOperationType);
                    }
                }
            }
        }
        return new ElementOperationsAndMergeRuleMarkers(
                lastNodeOperationType,
                attributeOperationTypeBuilder.build(),
                selector,
                overrideUsesSdkLibrarySelectors);
    }

    /**
     * Build a list of {@link XmlAttribute} from attributes on DOM Element.
     *
     * @param namedNodeMap attributes on DOM Element
     * @return list of {@link XmlAttribute}s
     */
    @NotNull
    private ImmutableList<XmlAttribute> buildXmlAttributes(NamedNodeMap namedNodeMap) {
        ImmutableList.Builder<XmlAttribute> attributesListBuilder = ImmutableList.builder();

        for (int i = 0; i < namedNodeMap.getLength(); i++) {
            Attr attribute = (Attr) namedNodeMap.item(i);
            attributesListBuilder.add(XmlAttribute.createXmlAttribute(this, attribute));
        }
        return attributesListBuilder.build();
    }

    /** Returns the owning {@link XmlDocument} */
    @NotNull
    public XmlDocument getDocument() {
        return mDocument;
    }

    @Nullable
    private static XmlDocument.Type getStoredOriginFileType(
            @NotNull Element xml, @NotNull XmlDocument document) {
        Object stored = xml.getUserData(document.getOriginFileTypeUserDataKey());
        return stored instanceof XmlDocument.Type ? (XmlDocument.Type) stored : null;
    }

    /** Returns the {@link XmlDocument.Type} of the document this element was authored in. */
    @NotNull
    XmlDocument.Type getOriginFileType() {
        return mOriginFileType;
    }

    /**
     * Returns true if a MAIN or OVERLAY manifest explicitly declared {@code tools:node="merge"} on
     * this element, or on a lower-priority MAIN or OVERLAY declaration that was merged into it.
     *
     * <p>The flag is sticky: it is stored as userData on the DOM element, so it survives later
     * rewrites of {@code tools:node} during merging, {@link #clone()}, rebuilding of child {@link
     * XmlElement}s, and {@link XmlDocument#resetRootNode()}. A LIBRARY manifest never sets it.
     */
    boolean hasExplicitNonLibraryMergeRule() {
        return Boolean.TRUE.equals(
                getXml().getUserData(mDocument.getExplicitMergeRuleUserDataKey()));
    }

    private void markExplicitNonLibraryMergeRule() {
        setExplicitNonLibraryMergeRule(true);
    }

    private void setExplicitNonLibraryMergeRule(boolean explicitMergeRule) {
        getXml().setUserData(
                mDocument.getExplicitMergeRuleUserDataKey(),
                Boolean.valueOf(explicitMergeRule),
                COPYING_USER_DATA_HANDLER);
    }

    /**
     * Returns true if this element's type represents an Android application component ({@code
     * <activity>}, {@code <activity-alias>}, {@code <service>}, {@code <receiver>} or {@code
     * <application><provider>}). Excludes {@code <queries><provider>} and any other non-{@code
     * <application>} {@code <provider>} elements.
     */
    boolean isAppOwnedComponentType() {
        if (!APP_OWNED_COMPONENT_NODE_TYPES.contains(getType())) {
            return false;
        }
        if (getType() == ManifestModel.NodeTypes.PROVIDER) {
            Node parent = getXml().getParentNode();
            if (!(parent instanceof Element)) {
                return false;
            }
            String parentName = parent.getNodeName();
            String unprefixedParentName = parentName.substring(parentName.indexOf(':') + 1);
            return SdkConstants.TAG_APPLICATION.equals(unprefixedParentName);
        }
        return true;
    }

    /**
     * Returns true if this element is a {@code MAIN}/{@code OVERLAY}-authored Android application
     * component (excluding {@code <queries><provider>}).
     */
    boolean isAppOwnedComponent() {
        return mOriginFileType != XmlDocument.Type.LIBRARY && isAppOwnedComponentType();
    }

    /** Returns the list of attributes for this xml element. */
    @NotNull
    public List<XmlAttribute> getAttributes() {
        return mAttributes;
    }

    @Nullable
    public XmlAttribute getFeatureFlagAttribute() {
        for (XmlAttribute attribute : getAttributes()) {
            if (attribute.getName().isInNamespace(NAMESPACE_URI)
                    && attribute.getName().getLocalName().equals(FeatureFlag.ATTRIBUTE_NAME)) {
                return attribute;
            }
        }
        return null;
    }

    /**
     * Removes given child from DOM and from this list of {@code mMergeableChildren}
     *
     * @param oldChild Child element to be deleted.
     * @return Child element we deleted, null if the child could not be deleted.
     */
    @Nullable
    public Node removeChild(Node oldChild) {
        Node nodeBeingDeleted = getXml().removeChild(oldChild);
        if (oldChild instanceof Element) {
            mMergeableChildren.remove(oldChild);
        }
        return nodeBeingDeleted;
    }

    @Nullable
    public Node removeChild(XmlElement oldChild) {
        return removeChild(oldChild.getXml());
    }

    public int getAttributeCount() {
        return getXml().getAttributes().getLength();
    }

    @NotNull
    public ImmutableList<String> getAttributeNames(Predicate<Node> nodePredicate) {
        NamedNodeMap attributes = getXml().getAttributes();
        var extraAttributeNames = new ImmutableList.Builder<String>();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node item = attributes.item(i);
            if (nodePredicate.test(item)) {
                extraAttributeNames.add(item.getNodeName());
            }
        }
        return extraAttributeNames.build();
    }

    /**
     * Inserts the node newChild before the existing child node refChild.
     *
     * @param newChild The node to insert.
     * @param refChild The node before which the new node must be inserted.
     * @return The inserted node.
     */
    @Nullable
    public Node insertBefore(Node newChild, Node refChild) {
        return insertBefore(newChild, refChild, mOriginFileType);
    }

    @Nullable
    public Node insertBefore(XmlElement newChild, Node refChild) {
        return insertBefore(newChild.getXml(), refChild, newChild.mOriginFileType);
    }

    @Nullable
    Node insertBefore(
            Node newChild, Node refChild, @NotNull XmlDocument.Type defaultOriginFileType) {
        Node nodeBeingInserted = getXml().insertBefore(newChild, refChild);
        if (nodeBeingInserted instanceof Element) {
            Element element = (Element) nodeBeingInserted;
            if (!mMergeableChildren.containsKey(element)) {
                boolean forceStoreOrigin = defaultOriginFileType != mOriginFileType;
                mMergeableChildren.put(
                        element,
                        new XmlElement(
                                element, mDocument, defaultOriginFileType, forceStoreOrigin));
            }
            mMergeableChildren = initMergeableChildren();
        }
        return nodeBeingInserted;
    }

    @Nullable
    public Node appendChild(XmlElement newChild) {
        // Re-wrap via appendChild(Node, Type) so attribute post-processing (such as FQCN expansion
        // after placeholder substitution when PostValidator.reOrderApplication() moves
        // <application>) still runs. Descendant provenance is preserved on the DOM Elements via
        // the owning XmlDocument's origin userData key.
        return appendChild(newChild.getXml(), newChild.mOriginFileType);
    }

    @Nullable
    public Node appendChild(Node newChild) {
        return appendChild(newChild, mOriginFileType);
    }

    @Nullable
    Node appendChild(Node newChild, @NotNull XmlDocument.Type defaultOriginFileType) {
        Node nodeBeingAppended = getXml().appendChild(newChild);
        if (nodeBeingAppended instanceof Element) {
            Element element = (Element) nodeBeingAppended;
            // Remove before re-inserting so mMergeableChildren stays in DOM order when
            // re-appending an already-attached child.
            mMergeableChildren.remove(element);
            boolean forceStoreOrigin = defaultOriginFileType != mOriginFileType;
            mMergeableChildren.put(
                    element,
                    new XmlElement(element, mDocument, defaultOriginFileType, forceStoreOrigin));
        }
        return nodeBeingAppended;
    }

    /**
     * Add a new Child Element with no Attributes.
     *
     * @param childTagName tag name of the child added to the element
     * @throws RuntimeException if we fail to add child element
     * @return child {@link XmlElement} object.
     */
    @NotNull
    public XmlElement addChildElement(String childTagName) {
        var document = getDocument();
        var childElement = document.getXml().createElement(childTagName);
        Node appendedChild = appendChild(childElement);
        if (!(appendedChild instanceof Element)) {
            throw new RuntimeException(
                    String.format(
                            "Unable to add %s element to %s element.", childTagName, getTagName()));
        }
        return findMergeableChild((Element) appendedChild).orElseThrow();
    }

    /** Add a new Element with a single specified Attribute to parentElement */
    public void addChildElementWithSingleAttribute(
            String childTagName, String nsUri, String attrName, String attrValue) {
        var childXmlElement = addChildElement(childTagName);
        var prefix = XmlUtils.lookupNamespacePrefix(childXmlElement.getXml(), nsUri, true);
        childXmlElement.setAttributeNS(nsUri, prefix + XmlUtils.NS_SEPARATOR + attrName, attrValue);
    }

    @NotNull
    public Optional<XmlElement> findMergeableChild(Element childElement) {
        return Optional.ofNullable(mMergeableChildren.get(childElement));
    }

    @NotNull
    public XmlElement createOrGetElementOfType(
            XmlDocument document,
            ManifestModel.NodeTypes nodeType,
            Consumer<XmlElement> postCreationAction) {
        Optional<XmlElement> optionalXmlElement = getFirstChildElementOfType(nodeType);
        if (optionalXmlElement.isPresent()) {
            return optionalXmlElement.get();
        }
        var elementName = document.getModel().toXmlName(nodeType);
        var node = getXml().getOwnerDocument().createElement(elementName);
        appendChild(node);
        var createdXmlElement = getFirstChildElementOfType(nodeType).get();
        postCreationAction.accept(createdXmlElement);
        return createdXmlElement;
    }

    public void setAttribute(String name, String value) {
        getXml().setAttribute(name, value);
        Attr attribute = getXml().getAttributeNode(name);
        checkAndUpdateXmlAttributesAndMergeRuleMarkers(attribute.getNamespaceURI());
    }

    public void setAttribute(XmlAttribute attribute, String value) {
        attribute.getXml().setValue(value);
        if (SdkConstants.TOOLS_URI.equals(attribute.getXml().getNamespaceURI())) {
            mSelectorsAndMergeRuleMarkers = extractOperationAndSelectors(getXml().getAttributes());
        }
    }

    public void addAttribute(XmlAttribute attribute, String value) {
        attribute.getName().addToNode(getXml(), value);
        checkAndUpdateXmlAttributesAndMergeRuleMarkers(attribute.getXml().getNamespaceURI());
    }

    public void addAttribute(String nsUri, String attrName, String attrValue) {
        var prefix = XmlUtils.lookupNamespacePrefix(getXml(), nsUri, true);
        setAttributeNS(nsUri, prefix + XmlUtils.NS_SEPARATOR + attrName, attrValue);
    }

    private void checkAndUpdateXmlAttributesAndMergeRuleMarkers(String affectedAttributeNamespace) {
        NamedNodeMap namedNodeMap = getXml().getAttributes();
        if (SdkConstants.TOOLS_URI.equals(affectedAttributeNamespace)) {
            mSelectorsAndMergeRuleMarkers = extractOperationAndSelectors(namedNodeMap);
        }
        mAttributes = buildXmlAttributes(namedNodeMap);
    }

    public void removeAttributeNS(String namespaceURI, String localName) {
        getXml().removeAttributeNS(namespaceURI, localName);
        checkAndUpdateXmlAttributesAndMergeRuleMarkers(namespaceURI);
    }

    public void removeAttribute(String name) {
        String attributeNamespaceUri =
                Optional.ofNullable(getXml().getAttributeNode(name))
                        .map(Attr::getNamespaceURI)
                        .orElse(null);
        getXml().removeAttribute(name);
        checkAndUpdateXmlAttributesAndMergeRuleMarkers(attributeNamespaceUri);
    }

    public void setAttributeNS(String namespaceURI, String qualifiedName, String value) {
        getXml().setAttributeNS(namespaceURI, qualifiedName, value);
        checkAndUpdateXmlAttributesAndMergeRuleMarkers(namespaceURI);
    }

    /**
     * Returns the {@link XmlAttribute} for an attribute present on this xml element, or {@link
     * Optional#empty()} if not present.
     *
     * @param attributeName the attribute name.
     */
    public Optional<XmlAttribute> getAttribute(NodeName attributeName) {
        for (XmlAttribute xmlAttribute : mAttributes) {
            if (xmlAttribute.getName().equals(attributeName)) {
                return Optional.of(xmlAttribute);
            }
        }
        return Optional.empty();
    }

    /**
     * Get the node operation type as optionally specified by the user. If the user did not
     * explicitly specify how conflicting elements should be handled, a {@link
     * NodeOperationType#MERGE} will be returned.
     */
    @NotNull
    public NodeOperationType getOperationType() {
        return mSelectorsAndMergeRuleMarkers.getNodeOperationType() != null
                ? mSelectorsAndMergeRuleMarkers.getNodeOperationType()
                : NodeOperationType.MERGE;
    }

    /**
     * Get the attribute operation type as optionally specified by the user. If the user did not
     * explicitly specify how conflicting attributes should be handled, a
     * {@link AttributeOperationType#STRICT} will be returned.
     */
    @NotNull
    public AttributeOperationType getAttributeOperationType(NodeName attributeName) {
        return mSelectorsAndMergeRuleMarkers
                .getAttributesOperationTypes()
                .getOrDefault(attributeName, AttributeOperationType.STRICT);
    }

    @NotNull
    public Collection<Map.Entry<NodeName, AttributeOperationType>> getAttributeOperations() {
        return mSelectorsAndMergeRuleMarkers.getAttributesOperationTypes().entrySet();
    }

    @NotNull
    public List<OverrideLibrarySelector> getOverrideUsesSdkLibrarySelectors() {
        return mSelectorsAndMergeRuleMarkers.getOverrideUsesSdkLibrarySelectors();
    }


    @NotNull
    @Override
    public SourcePosition getPosition() {
        return XmlDocument.getNodePosition(this);
    }

    @NotNull
    @Override
    public SourceFile getSourceFile() {
        return mDocument.getSourceFile();
    }

    /**
     * Merge this xml element with a lower priority node.
     *
     * <p>For now, attributes will be merged. If present on both xml elements, a warning will be
     * issued and the attribute merge will be rejected.
     *
     * @param lowerPriorityNode lower priority Xml element to merge with.
     * @param mergingReport the merging report to log errors and actions.
     * @param processCancellationChecker checks if the request to merge is cancelled.
     */
    public void mergeWithLowerPriorityNode(
            @NotNull XmlElement lowerPriorityNode,
            @NotNull MergingReport.Builder mergingReport,
            ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {
        mergeWithLowerPriorityNode(
                lowerPriorityNode, mergingReport, processCancellationChecker, getOperationType());
    }

    private void mergeWithLowerPriorityNode(
            @NotNull XmlElement lowerPriorityNode,
            @NotNull MergingReport.Builder mergingReport,
            ManifestMerger2.ProcessCancellationChecker processCancellationChecker,
            @NotNull NodeOperationType effectiveOperation) {
        processCancellationChecker.check();
        if (mSelectorsAndMergeRuleMarkers.getSelector() != null
                && !mSelectorsAndMergeRuleMarkers
                        .getSelector()
                        .isResolvable(getDocument().getSelectors())) {
            mergingReport.addMessage(
                    getSourceFilePosition(),
                    MergingReport.Record.Severity.ERROR,
                    String.format(
                            "'tools:selector=\"%1$s\"' is not a valid library identifier, "
                                    + "valid identifiers are : %2$s",
                            mSelectorsAndMergeRuleMarkers.getSelector().toString(),
                            Joiner.on(',').join(mDocument.getSelectors().getKeys())));
            return;

        }
        mergingReport.getLogger().verbose("Merging " + getId()
                + " with lower " + lowerPriorityNode.printPosition());

        // workaround for 0.12 release and overlay treatment of manifest entries. This will
        // need to be expressed in the model instead.
        MergeType mergeType = getType().getMergeType();
        // if element we are merging in is not a library (an overlay or an application),  we should
        // always merge the <manifest> attributes otherwise, we do not merge the libraries
        // <manifest> attributes.
        if (isA(ManifestModel.NodeTypes.MANIFEST)
                && lowerPriorityNode.getDocument().getFileType() != XmlDocument.Type.LIBRARY) {
            mergeType = MergeType.MERGE;
        }

        // record the fact the lower priority element is merged into this one.
        mergingReport
                .getActionRecorder()
                .recordNodeAction(lowerPriorityNode, Actions.ActionType.MERGED);

        if (mergeType != MergeType.MERGE_CHILDREN_ONLY) {
            // make a copy of all the attributes metadata, it will eliminate elements from this
            // list as it finds them explicitly defined in the lower priority node.
            // At the end of the explicit attributes processing, the remaining elements of this
            // list will need to be checked for default value that may clash with a locally
            // defined attribute.
            List<AttributeModel> attributeModels =
                    new ArrayList<>(lowerPriorityNode.getType().getAttributeModels());

            // merge explicit attributes from lower priority node.
            for (XmlAttribute lowerPriorityAttribute : lowerPriorityNode.getAttributes()) {
                processCancellationChecker.check();
                // Attribute merge directives (tools:replace, tools:remove, tools:strict,
                // tools:ignore_warning) and node merge directives (tools:node, tools:selector)
                // are a first-party conflict-resolution DSL; a LIBRARY must not propagate them
                // onto a higher-priority element's operation map.
                if (lowerPriorityNode.getDocument().getFileType() == XmlDocument.Type.LIBRARY
                        && isLibraryDisallowedToolsAttribute(
                                lowerPriorityNode.getType(), lowerPriorityAttribute.getXml())) {
                    warnIgnoredLibraryToolsAttribute(
                            lowerPriorityNode, lowerPriorityAttribute, mergingReport);
                    continue;
                }
                boolean skipIfNotPresentOnBothManifests = false;
                if (lowerPriorityAttribute.getModel() != null) {
                    skipIfNotPresentOnBothManifests =
                            lowerPriorityAttribute
                                    .getModel()
                                    .getMergingPolicy()
                                    .removeIfNotPresentOnBothManifests();
                }
                lowerPriorityAttribute.mergeInHigherPriorityElement(
                        this, mergingReport, skipIfNotPresentOnBothManifests);
                if (lowerPriorityAttribute.getModel() != null) {
                    attributeModels.remove(lowerPriorityAttribute.getModel());
                }
            }

            // merge implicit default values from lower priority node when we have an explicit
            // attribute declared on this node.
            for (AttributeModel attributeModel : attributeModels) {
                processCancellationChecker.check();
                if (attributeModel.getDefaultValue() != null) {
                    Optional<XmlAttribute> myAttribute = getAttribute(attributeModel.getName());
                    myAttribute.ifPresent(
                            xmlAttribute ->
                                    xmlAttribute.mergeWithLowerPriorityDefaultValue(
                                            mergingReport, lowerPriorityNode));
                }
            }

            // Remove attributes that are only in higher priority manifest if
            // removeIfNotPresentOnBothManifests is true
            List<XmlAttribute> higherPriorityAttributes = getAttributes();
            for (XmlAttribute attribute : higherPriorityAttributes) {
                if (attribute.getModel() != null
                        && attribute
                                .getModel()
                                .getMergingPolicy()
                                .removeIfNotPresentOnBothManifests()) {
                    if (lowerPriorityNode.getAttribute(attribute.getName()).isEmpty()) {
                        // record the fact the attribute was actively removed in the merge.
                        mergingReport
                                .getActionRecorder()
                                .recordAttributeAction(
                                        attribute,
                                        Actions.ActionType.MERGED,
                                        AttributeOperationType.REMOVE);
                        removeAttribute(attribute.getName().toString());
                    }
                }
            }
        }

        // Carry over an explicit tools:node="merge" opt-in from a lower-priority MAIN/OVERLAY
        // declaration of the same element unless this element is a LIBRARY element or its
        // original or effective node operation is not MERGE.
        NodeOperationType originalOperation =
                mDocument.originalNodeOperation.getOrDefault(getXml(), getOperationType());
        if (mOriginFileType != XmlDocument.Type.LIBRARY
                && originalOperation == NodeOperationType.MERGE
                && effectiveOperation == NodeOperationType.MERGE
                && lowerPriorityNode.hasExplicitNonLibraryMergeRule()) {
            markExplicitNonLibraryMergeRule();
        }

        // are we supposed to merge children ?
        if (mSelectorsAndMergeRuleMarkers.getNodeOperationType()
                != NodeOperationType.MERGE_ONLY_ATTRIBUTES) {
            mergeChildren(lowerPriorityNode, mergingReport, processCancellationChecker);
        } else {
            // record rejection of the lower priority node's children .
            for (XmlElement lowerPriorityChild : lowerPriorityNode.getMergeableElements()) {
                if (lowerPriorityChild.isIgnoredLibraryInstrumentation()) {
                    continue;
                }
                mergingReport
                        .getActionRecorder()
                        .recordNodeAction(this, Actions.ActionType.REJECTED, lowerPriorityChild);
            }
        }
    }

    private static boolean isLibraryDisallowedToolsAttribute(
            @NotNull ManifestModel.NodeTypes nodeType, @NotNull Attr attribute) {
        if (isAttributeOperationToolsAttribute(attribute)) {
            return true;
        }
        if (isNodeOperationOrSelectorToolsAttribute(attribute)) {
            return !isLibraryNodeOperationAllowed(nodeType);
        }
        return false;
    }

    private static boolean isLibraryNodeOperationAllowed(
            @NotNull ManifestModel.NodeTypes nodeType) {
        // Legacy compatibility for library <uses-permission tools:node="..."/>
        // (see 102_tools_node_operation_ordering.xml and 78d_removeAll_permissions.xml).
        return nodeType == ManifestModel.NodeTypes.USES_PERMISSION;
    }

    private static boolean isLibraryDisallowedNodeRemovalElement(@NotNull XmlElement element) {
        if (element.getDocument().getFileType() != XmlDocument.Type.LIBRARY
                || isLibraryNodeOperationAllowed(element.getType())) {
            return false;
        }
        NodeOperationType operationType =
                element.mSelectorsAndMergeRuleMarkers.getNodeOperationType();
        return operationType == NodeOperationType.REMOVE
                || operationType == NodeOperationType.REMOVE_ALL;
    }

    private static boolean isAttributeOperationToolsAttribute(@NotNull Attr attribute) {
        if (!SdkConstants.TOOLS_URI.equals(attribute.getNamespaceURI())) {
            return false;
        }
        String localName = attribute.getLocalName();
        return localName != null
                && ATTRIBUTE_OPERATION_CONSTANT_NAMES.contains(
                        SdkUtils.xmlNameToConstantName(localName));
    }

    private static boolean isNodeOperationOrSelectorToolsAttribute(@NotNull Attr attribute) {
        if (!SdkConstants.TOOLS_URI.equals(attribute.getNamespaceURI())) {
            return false;
        }
        String localName = attribute.getLocalName();
        return NodeOperationType.NODE_LOCAL_NAME.equals(localName)
                || Selector.SELECTOR_LOCAL_NAME.equals(localName);
    }

    private static void removeAttributeFromImportedElement(
            @NotNull Element importedElement, @NotNull Attr sourceAttr) {
        if (sourceAttr.getNamespaceURI() != null) {
            importedElement.removeAttributeNS(
                    sourceAttr.getNamespaceURI(), sourceAttr.getLocalName());
        } else {
            importedElement.removeAttribute(sourceAttr.getName());
        }
    }

    private static void warnIgnoredLibraryToolsAttribute(
            @NotNull XmlElement owner,
            @NotNull XmlAttribute attribute,
            @NotNull MergingReport.Builder mergingReport) {
        mergingReport.addMessage(
                attribute,
                MergingReport.Record.Severity.WARNING,
                String.format(
                        "%1$s in library manifest %2$s is ignored; library manifests cannot"
                                + " use tools: merge directives. Move it to the application's"
                                + " manifest if needed.",
                        attribute.getName(), owner.printPosition()));
    }

    private static void warnIgnoredLibraryRemovalElement(
            @NotNull XmlElement element, @NotNull MergingReport.Builder mergingReport) {
        mergingReport.addMessage(
                element,
                MergingReport.Record.Severity.WARNING,
                String.format(
                        "%1$s with tools:node=\"%2$s\" in library manifest %3$s is ignored;"
                                + " library manifests cannot use tools: merge directives."
                                + " Move it to the application's manifest if needed.",
                        element.getId(),
                        element.getOperationType().toCamelCaseName(),
                        element.printPosition()));
    }

    @NotNull
    public ImmutableList<XmlElement> getMergeableElements() {
        return ImmutableList.copyOf(mMergeableChildren.values());
    }

    boolean isIgnoredLibraryInstrumentation() {
        return isA(ManifestModel.NodeTypes.INSTRUMENTATION)
                && getDocument().isIgnoreLibraryInstrumentation();
    }

    /**
     * Returns a child of a particular type and a particular key.
     *
     * @param type the requested child type.
     * @param keyValue the requested child key.
     * @return the child or {@link Optional#empty()} if no child of this type and key exist.
     */
    @NotNull
    public Optional<XmlElement> getNodeByTypeAndKey(
            ManifestModel.NodeTypes type, @Nullable String keyValue) {

        for (XmlElement xmlElement : mMergeableChildren.values()) {
            if (xmlElement.isA(type) &&
                    (keyValue == null || keyValue.equals(xmlElement.getKey()))) {
                return Optional.of(xmlElement);
            }
        }
        return Optional.empty();
    }

    /**
     * Returns the first child of a particular type.
     *
     * @param type the requested child type.
     * @return the child or {@link Optional#empty()} if no child of this type exist.
     */
    public Optional<XmlElement> getFirstNodeByType(ManifestModel.NodeTypes type) {
        for (XmlElement xmlElement : mMergeableChildren.values()) {
            if (xmlElement.isA(type)) {
                return Optional.of(xmlElement);
            }
        }
        return Optional.empty();
    }

    /**
     * Returns all immediate children of this node for a particular type, irrespective of their
     * key.
     * @param type the type of children element requested.
     * @return the list (potentially empty) of children.
     */
    @NotNull
    public ImmutableList<XmlElement> getAllNodesByType(ManifestModel.NodeTypes type) {
        ImmutableList.Builder<XmlElement> listBuilder = ImmutableList.builder();
        for (XmlElement mergeableChild : mMergeableChildren.values()) {
            if (mergeableChild.isA(type)) {
                listBuilder.add(mergeableChild);
            }
        }
        return listBuilder.build();
    }

    // merge this higher priority node with a lower priority node.
    public void mergeChildren(
            @NotNull XmlElement lowerPriorityNode,
            @NotNull MergingReport.Builder mergingReport,
            @NotNull ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {
        if (isA(ManifestModel.NodeTypes.PROCESSES)
                && (ProcessesPermissionMerger.hasDirectProcessPermissionChild(this)
                        || ProcessesPermissionMerger.hasDirectProcessPermissionChild(
                                lowerPriorityNode))) {
            ProcessesPermissionMerger.merge(
                    this, lowerPriorityNode, mergingReport, processCancellationChecker);
            return;
        }
        List<RemoveAllMarker> preExistingRemoveAllMarkers = snapshotRemoveAllMarkers();
        List<XmlElement> preExistingChildren = getMergeableElements();
        List<XmlElement> preExistingBudgets =
                getAllNodesByType(ManifestModel.NodeTypes.MEMORY_BUDGET);
        List<XmlElement> addedLowerPriorityBudgets = new ArrayList<>();
        List<kotlin.Pair<XmlElement, Optional<XmlElement>>> deferredRemoveAlls = null;
        var mappedNodes =
                mapMergingElements(
                        lowerPriorityNode,
                        this,
                        processCancellationChecker,
                        mergingReport,
                        child ->
                                isMultiKeyRemoveAllTargetType(child.getType())
                                        && shouldIgnore(
                                                child, mergingReport, preExistingRemoveAllMarkers));
        for (var pair : mappedNodes) {
            var lowerPriorityChild = pair.getFirst();
            var matchingNode = pair.getSecond();
            processCancellationChecker.check();
            if (!isMultiKeyRemoveAllTargetType(lowerPriorityChild.getType())
                    && shouldIgnore(
                            lowerPriorityChild, mergingReport, preExistingRemoveAllMarkers)) {
                continue;
            }
            if (isMultiKeyRemoveAllTargetType(lowerPriorityChild.getType())
                    && lowerPriorityChild.getOperationType() == NodeOperationType.REMOVE_ALL) {
                // Apply after same-manifest siblings so a propagated remove_all neither rejects
                // later siblings nor overwrites a matched higher element's operation before merge.
                if (deferredRemoveAlls == null) {
                    deferredRemoveAlls = new ArrayList<>();
                }
                deferredRemoveAlls.add(pair);
                continue;
            }
            if (matchingNode.isEmpty()
                    && lowerPriorityChild.isA(ManifestModel.NodeTypes.MEMORY_BUDGET)) {
                addedLowerPriorityBudgets.add(addElement(lowerPriorityChild, mergingReport));
            } else if (matchingNode.isEmpty()
                    && isA(ManifestModel.NodeTypes.PROCESS)
                    && ProcessesPermissionMerger.isProcessPermission(lowerPriorityChild)) {
                // Place lower-priority permissions before higher-priority ones so higher wins
                // under Android's sequential ParsedProcessUtils evaluation.
                Node insertionRef =
                        ProcessesPermissionMerger.findFirstPermissionAnchor(preExistingChildren);
                XmlElement addedPermission =
                        addElementBefore(lowerPriorityChild, insertionRef, mergingReport);
                ProcessesPermissionMerger.copySubtreeSourcePositions(
                        lowerPriorityChild.getXml(), addedPermission.getXml());
            } else {
                mergeChild(
                        lowerPriorityChild,
                        mergingReport,
                        matchingNode,
                        processCancellationChecker);
            }
        }
        if (deferredRemoveAlls != null) {
            for (var pair : deferredRemoveAlls) {
                mergeChild(
                        pair.getFirst(),
                        mergingReport,
                        pair.getSecond(),
                        processCancellationChecker);
            }
        }
        if (!preExistingBudgets.isEmpty() && !addedLowerPriorityBudgets.isEmpty()) {
            MemoryBudgetOrdering.reorder(this, preExistingBudgets, addedLowerPriorityBudgets);
        }
    }

    /** Sets the feature flag attribute on the XML element. */
    public XmlElement setFeatureFlag(String value) {
        setAttributeNS(NAMESPACE_URI, QUALIFIED_ATTRIBUTE_NAME, value);
        return this;
    }

    /**
     * Returns true if this element supports having a tools:selector decoration, false otherwise.
     */
    public boolean supportsSelector() {
        return getOperationType().isSelectable();
    }

    /**
     * Check that given namespace is declared on the element and create one if not.
     *
     * @see XmlUtils#lookupNamespacePrefix(Node, String, boolean)
     * @param nsUri The namespace URI of which the prefix is to be found
     * @param defaultPrefix The default prefix (root) to use if the namespace is not found. If null,
     *     do not create a new namespace if this URI is not defined for the document.
     */
    public void enforceNamespaceDeclaration(String nsUri, String defaultPrefix) {
        XmlUtils.lookupNamespacePrefix(getXml(), nsUri, defaultPrefix, true);
    }

    /**
     * Merge a child of a lower priority node into the given child of a higher priority node.
     *
     * @param lowerPriorityChild Child of a low priority xml element
     * @param mergingReport Merge report to record changes
     * @param thisChildOptional Child of this xml element into which the {@code lowPriorityChild} is
     *     merged.
     * @param processCancellationChecker checks if the request to merge is cancelled.
     */
    void mergeChild(
            @NotNull XmlElement lowerPriorityChild,
            @NotNull MergingReport.Builder mergingReport,
            Optional<XmlElement> thisChildOptional,
            ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {

        ILogger logger = mergingReport.getLogger();

        // If this a custom element, we just blindly merge it in.
        if (lowerPriorityChild.getType() == ManifestModel.NodeTypes.CUSTOM) {
            handleCustomElement(lowerPriorityChild, mergingReport);
            return;
        }

        // only in the lower priority document ?
        if (thisChildOptional.isEmpty()) {
            addElement(lowerPriorityChild, mergingReport);
            return;
        }
        // it's defined in both files.
        logger.verbose(lowerPriorityChild.getId() + " defined in both files...");

        XmlElement thisChild = thisChildOptional.get();
        switch (thisChild.getType().getMergeType()) {
            case CONFLICT:
                mergingReport.addMessage(
                        this,
                        MergingReport.Record.Severity.ERROR,
                        String.format(
                                "Node %1$s cannot be present in more than one input file and it's "
                                        + "present at %2$s and %3$s",
                                thisChild.getType(),
                                thisChild.printPosition(),
                                lowerPriorityChild.printPosition()));
                break;
            case ALWAYS:

                // no merging, we consume the lower priority node unmodified.
                // if the two elements are equal, just skip it.

                // but check first that we are not supposed to replace or remove it.
                @NotNull
                NodeOperationType operationType =
                        calculateNodeOperationType(thisChild, lowerPriorityChild);
                if (operationType == NodeOperationType.REMOVE
                        || operationType == NodeOperationType.REPLACE) {
                    mergingReport
                            .getActionRecorder()
                            .recordNodeAction(
                                    thisChild, Actions.ActionType.REJECTED, lowerPriorityChild);
                    break;
                }

                if (thisChild.getType().areMultipleDeclarationAllowed()) {
                    mergeChildrenWithMultipleDeclarations(lowerPriorityChild, mergingReport);
                } else {
                    if (!thisChild.isEquals(lowerPriorityChild)) {
                        addElement(lowerPriorityChild, mergingReport);
                    }
                }
                break;
            default:
                // 2 nodes exist, some merging need to happen
                handleTwoElementsExistence(
                        thisChild, lowerPriorityChild, mergingReport, processCancellationChecker);
                break;
        }
    }

    /**
     * Handles presence of custom elements (elements not part of the android or tools
     * namespaces). Such elements are merged unchanged into the resulting document, and
     * optionally, the namespace definition is added to the merged document root element.
     * @param customElement the custom element present in the lower priority document.
     * @param mergingReport the merging report to log errors and actions.
     */
    private void handleCustomElement(@NotNull XmlElement customElement,
            @NotNull MergingReport.Builder mergingReport) {
        addElement(customElement, mergingReport);

        // add the custom namespace to the document generation.
        String nodeName = customElement.getXml().getNodeName();
        if (!nodeName.contains(":")) {
            return;
        }
        @NotNull String prefix = nodeName.substring(0, nodeName.indexOf(':'));
        String namespace = customElement.getDocument().getRootNode()
                .getXml().getAttribute(SdkConstants.XMLNS_PREFIX + prefix);

        if (namespace != null) {
            getDocument()
                    .getRootNode()
                    .setAttributeNS(
                            SdkConstants.XMLNS_URI, SdkConstants.XMLNS_PREFIX + prefix, namespace);
        }
    }

    /**
     * Merges two children when this children's type allow multiple elements declaration with the
     * same key value. In that case, we only merge the lower priority child if there is not already
     * an element with the same key value that is equal to the lower priority child. Two children
     * are equals if they have the same attributes and children declared irrespective of the
     * declaration order.
     *
     * @param lowerPriorityChild the lower priority element's child.
     * @param mergingReport the merging report to log errors and actions.
     */
    private void mergeChildrenWithMultipleDeclarations(
            @NotNull XmlElement lowerPriorityChild,
            @NotNull MergingReport.Builder mergingReport) {

        Preconditions.checkArgument(lowerPriorityChild.getType().areMultipleDeclarationAllowed());
        if (lowerPriorityChild.getType().areMultipleDeclarationAllowed()) {
            for (XmlElement sameTypeChild : getAllNodesByType(lowerPriorityChild.getType())) {
                if (sameTypeChild.getId().equals(lowerPriorityChild.getId()) &&
                        sameTypeChild.isEquals(lowerPriorityChild)) {
                    return;
                }
            }
        }
        // if we end up here, we never found a child of this element with the same key and strictly
        // equals to the lowerPriorityChild so we should merge it in.
        addElement(lowerPriorityChild, mergingReport);
    }

    /**
     * Determine if we should completely ignore a child from any merging activity. There are 2
     * situations where we should ignore a lower priority child :
     *
     * <p>
     *
     * <ul>
     *   <li>The associated {@link ManifestModel.NodeTypes} is annotated with {@link
     *       MergeType#IGNORE}
     *   <li>This element has a child of the same type with no key that has a '
     *       tools:node="removeAll"' attribute.
     * </ul>
     *
     * @param lowerPriorityChild the lower priority child we should determine eligibility for
     *     merging.
     * @return true if the element should be ignored, false otherwise.
     */
    boolean shouldIgnore(
            @NotNull XmlElement lowerPriorityChild,
            @NotNull MergingReport.Builder mergingReport,
            @NotNull List<RemoveAllMarker> preExistingRemoveAllMarkers) {

        if (lowerPriorityChild.getType().getMergeType() == MergeType.IGNORE) {
            return true;
        }

        // See if the lowerPriorityChild's XmlDocument.Type is mergeable. For example, <dist:module>
        // elements are only mergeable from OVERLAY or MAIN types, not LIBRARY types.
        if (!lowerPriorityChild.getType().canMergeWithLowerPriority(lowerPriorityChild)) {
            return true;
        }

        if (lowerPriorityChild.isIgnoredLibraryInstrumentation()) {
            return true;
        }

        // Ignore disallowed library tools:node="remove"/"removeAll" deletion markers so a library
        // cannot delete higher-priority or subsequent libraries' elements or inject empty stubs.
        if (isLibraryDisallowedNodeRemovalElement(lowerPriorityChild)) {
            warnIgnoredLibraryRemovalElement(lowerPriorityChild, mergingReport);
            return true;
        }

        if (isMultiKeyRemoveAllTargetType(lowerPriorityChild.getType())) {
            for (RemoveAllMarker marker : preExistingRemoveAllMarkers) {
                if (!marker.element.isA(lowerPriorityChild.getType())) {
                    continue;
                }
                if (marker.selector == null || marker.selector.appliesTo(lowerPriorityChild)) {
                    mergingReport
                            .getActionRecorder()
                            .recordNodeAction(
                                    marker.element,
                                    Actions.ActionType.REJECTED,
                                    lowerPriorityChild);
                    return true;
                }
            }
            return false;
        }

        // do we have an element of the same type of that child with no key ?
        Optional<XmlElement> thisChildElementOptional =
                getNodeByTypeAndKey(lowerPriorityChild.getType(), null /* keyValue */);
        if (thisChildElementOptional.isEmpty()) {
            return false;
        }
        XmlElement thisChild = thisChildElementOptional.get();

        // are we supposed to delete all occurrences and if yes, is there a selector defined to
        // filter which elements should be deleted.
        boolean shouldDelete =
                thisChild.mSelectorsAndMergeRuleMarkers.getNodeOperationType()
                                == NodeOperationType.REMOVE_ALL
                        && (thisChild.mSelectorsAndMergeRuleMarkers.getSelector() == null
                                || thisChild
                                        .mSelectorsAndMergeRuleMarkers
                                        .getSelector()
                                        .appliesTo(lowerPriorityChild));
        // if we should discard this child element, record the action.
        if (shouldDelete) {
            mergingReport
                    .getActionRecorder()
                    .recordNodeAction(thisChild, Actions.ActionType.REJECTED, lowerPriorityChild);
        }
        return shouldDelete;
    }

    /**
     * Handle 2 elements (of same identity) merging. higher priority one has a tools:node="remove",
     * remove the low priority one higher priority one has a tools:node="replace", replace the low
     * priority one higher priority one has a tools:node="strict", flag the error if not equals.
     * default or tools:node="merge", merge the two elements.
     *
     * @param higherPriority the higher priority node.
     * @param lowerPriority the lower priority element.
     * @param mergingReport the merging report to log errors and actions.
     * @param processCancellationChecker checks if the request to merge is cancelled.
     */
    @NotNull
    NodeOperationType handleTwoElementsExistence(
            @NotNull XmlElement higherPriority,
            @NotNull XmlElement lowerPriority,
            @NotNull MergingReport.Builder mergingReport,
            @NotNull ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {

        @NotNull NodeOperationType operationType = calculateNodeOperationType(higherPriority, lowerPriority);
        // 2 nodes exist, 3 possibilities :
        //  higher priority one has a tools:node="remove", remove the low priority one
        //  higher priority one has a tools:node="replace", replace the low priority one
        //  higher priority one has a tools:node="strict", flag the error if not equals.
        switch (operationType) {
            case MERGE:
            case MERGE_ONLY_ATTRIBUTES:
                // record the action
                mergingReport.getActionRecorder().recordNodeAction(higherPriority,
                        Actions.ActionType.MERGED, lowerPriority);
                // and perform the merge
                higherPriority.mergeWithLowerPriorityNode(
                        lowerPriority, mergingReport, processCancellationChecker, operationType);
                break;
            case REMOVE:
            case REPLACE:
                // so far remove and replace and similar, the post validation will take
                // care of removing this node in the case of REMOVE.

                // just don't import the lower priority node and record the action.
                mergingReport.getActionRecorder().recordNodeAction(higherPriority,
                        Actions.ActionType.REJECTED, lowerPriority);
                break;
            case STRICT:
                Optional<String> compareMessage = higherPriority.compareTo(lowerPriority);
                // flag error.
                compareMessage.ifPresent(
                        s ->
                                mergingReport.addMessage(
                                        this,
                                        MergingReport.Record.Severity.ERROR,
                                        String.format(
                                                "Node %1$s at %2$s is tagged with"
                                                    + " tools:node=\"strict\", yet %3$s at %4$s is"
                                                    + " different : %5$s",
                                                higherPriority.getId(),
                                                higherPriority.printPosition(),
                                                lowerPriority.getId(),
                                                lowerPriority.printPosition(),
                                                s)));
                break;
            default:
                mergingReport.getLogger().error(null /* throwable */,
                        "Unhandled node operation type %s", higherPriority.getOperationType());
                break;
        }
        return operationType;
    }

    /**
     * Calculate the effective node operation type for a higher priority node when a lower priority
     * node is queried for merge.
     *
     * @param higherPriority the higher priority node which may have a {@link NodeOperationType}
     *     declaration and may also have a {@link Selector} declaration.
     * @param lowerPriority the lower priority node that is elected for merging with the higher
     *     priority node.
     * @return the effective {@link NodeOperationType} that should be used to affect higher and
     *     lower priority nodes merging.
     */

    /**
     * higherPriority will always dominate lowerPriority if they differ, so returning the
     * higherPriority node operation is sufficient except when
     * ((highPriority.mMergeRuleMarkers.getNodeOperationType() == null || MERGE) &&
     * lowerPriority.mNodeOperation == REMOVE || REMOVE_ALL)). Because of the actual merging merges
     * from highest priority manifest to the lowest priority manifest, the node operation in the
     * lowerPriority is needed in the next round, therefore override the node operation in
     * higherPriority with the one in the lowerPriority and record the original node operation in
     * the higherPriority (it will be used later in Post Validator)
     *
     * <p>when the node operation in higherPriority is null or MERGE and lowerPriority's node
     * operation is REMOVE or REMOVE_ALL, the returned node operation type can not be MERGE
     * otherwise the lowerPriority itself will be merged instead of being removed, change the
     * operation node to REPLACE will make sure that the lowerPriority itself won't be merged
     */
    @NotNull
    private static NodeOperationType calculateNodeOperationType(
            @NotNull XmlElement higherPriority, @NotNull XmlElement lowerPriority) {

        @NotNull NodeOperationType operationType = higherPriority.getOperationType();
        boolean allowLowerPriorityNodeOperation =
                lowerPriority.getDocument().getFileType() != XmlDocument.Type.LIBRARY
                        || isLibraryNodeOperationAllowed(lowerPriority.getType());
        if (allowLowerPriorityNodeOperation
                && lowerPriority.mSelectorsAndMergeRuleMarkers.getNodeOperationType() != null) {
            // two special cases where operationType can't equal to
            // higherPriority.getOperationType()
            if (higherPriority.getOperationType() == NodeOperationType.MERGE
                    && (lowerPriority.mSelectorsAndMergeRuleMarkers.getNodeOperationType()
                                    == NodeOperationType.REMOVE
                            || lowerPriority.mSelectorsAndMergeRuleMarkers.getNodeOperationType()
                                    == NodeOperationType.REMOVE_ALL)) {
                operationType = NodeOperationType.REPLACE;
            }
            // record the original node operation in the higherPriority
            if (higherPriority.getDocument().originalNodeOperation.get(higherPriority.getXml())
                    == null) {
                higherPriority
                        .getDocument()
                        .originalNodeOperation
                        .put(higherPriority.getXml(), higherPriority.getOperationType());
            }
            // overwrite the node operation in higherPriority with the one in the lowerPriority
            higherPriority.setAttributeNS(
                    SdkConstants.TOOLS_URI,
                    "tools:node",
                    lowerPriority
                            .mSelectorsAndMergeRuleMarkers
                            .getNodeOperationType()
                            .toString()
                            .toLowerCase(Locale.US));
        }
        // if the operation's selector exists and the lower priority node is not selected,
        // we revert to default operation type which is merge.
        if (higherPriority.supportsSelector()
                && higherPriority.mSelectorsAndMergeRuleMarkers.getSelector() != null
                && !higherPriority
                        .mSelectorsAndMergeRuleMarkers
                        .getSelector()
                        .appliesTo(lowerPriority)) {
            operationType = NodeOperationType.MERGE;
        }
        return operationType;
    }

    /**
     * Add an element and its leading comments as the last sub-element of the current element.
     *
     * @param elementToBeAdded xml element to be added to the current element.
     * @param mergingReport the merging report to log errors and actions.
     */
    @NotNull
    XmlElement addElement(
            @NotNull XmlElement elementToBeAdded, @NotNull MergingReport.Builder mergingReport) {
        return addElementBefore(elementToBeAdded, null, mergingReport);
    }

    /**
     * Add an element and its leading comments before {@code refChild}, or as the last sub-element
     * when {@code refChild} is {@code null}.
     */
    @NotNull
    XmlElement addElementBefore(
            @NotNull XmlElement elementToBeAdded,
            @Nullable Node refChild,
            @NotNull MergingReport.Builder mergingReport) {
        return addElementBeforeWithCommentsFrom(
                elementToBeAdded, elementToBeAdded, refChild, mergingReport);
    }

    /**
     * Add an element before {@code refChild} (or as the last sub-element when {@code refChild} is
     * {@code null}), adopting leading comments from {@code commentSource} when non-null.
     */
    @NotNull
    XmlElement addElementBeforeWithCommentsFrom(
            @NotNull XmlElement elementToBeAdded,
            @Nullable XmlElement commentSource,
            @Nullable Node refChild,
            @NotNull MergingReport.Builder mergingReport) {
        List<Node> comments =
                commentSource == null ? null : getLeadingComments(commentSource.getXml());

        // only in the new file, just import it.
        Element importedElement =
                (Element) getXml().getOwnerDocument().importNode(elementToBeAdded.getXml(), true);
        // Filter attributes and descendant elements that cannot be merged from lower-priority
        // documents (including disallowed library tools:* merge directives and removal markers)
        // and record matching actions before attaching the imported node.
        recordAndFilterAddedSubtree(elementToBeAdded, importedElement, mergingReport, true);
        if (refChild == null) {
            appendChild(importedElement, elementToBeAdded.mOriginFileType);
        } else {
            insertBefore(importedElement, refChild, elementToBeAdded.mOriginFileType);
        }

        // also adopt the child's comments if any.
        if (comments != null) {
            for (Node comment : comments) {
                Node newComment = getXml().getOwnerDocument().adoptNode(comment);
                insertBefore(newComment, importedElement);
            }
        }

        mergingReport.getLogger().verbose("Adopted " + importedElement);
        return findMergeableChild(importedElement).orElseThrow();
    }

    boolean isWildcardProcessesPermission() {
        return Boolean.TRUE.equals(
                getXml().getUserData(mDocument.getWildcardProcessesPermissionUserDataKey()));
    }

    void markWildcardProcessesPermission() {
        getXml().setUserData(
                        mDocument.getWildcardProcessesPermissionUserDataKey(),
                        Boolean.TRUE,
                        COPYING_USER_DATA_HANDLER);
    }

    boolean isPostValidationOnlyProcessesPermission() {
        return Boolean.TRUE.equals(
                getXml().getUserData(
                                mDocument.getPostValidationOnlyProcessesPermissionUserDataKey()));
    }

    void markPostValidationOnlyProcessesPermission() {
        getXml().setUserData(
                        mDocument.getPostValidationOnlyProcessesPermissionUserDataKey(),
                        Boolean.TRUE,
                        COPYING_USER_DATA_HANDLER);
    }

    private static boolean isMultiKeyRemoveAllTargetType(@NotNull ManifestModel.NodeTypes type) {
        return type == ManifestModel.NodeTypes.MEMORY_BUDGET
                || type == ManifestModel.NodeTypes.PROCESS
                || type == ManifestModel.NodeTypes.ALLOW_PERMISSION
                || type == ManifestModel.NodeTypes.DENY_PERMISSION;
    }

    static final class RemoveAllMarker {
        @NotNull final XmlElement element;
        @Nullable final Selector selector;

        RemoveAllMarker(@NotNull XmlElement element, @Nullable Selector selector) {
            this.element = element;
            this.selector = selector;
        }
    }

    @NotNull
    List<RemoveAllMarker> snapshotRemoveAllMarkers() {
        List<RemoveAllMarker> markers = null;
        for (XmlElement child : getMergeableElements()) {
            if (isMultiKeyRemoveAllTargetType(child.getType())
                    && child.mSelectorsAndMergeRuleMarkers.getNodeOperationType()
                            == NodeOperationType.REMOVE_ALL) {
                if (markers == null) {
                    markers = new ArrayList<>();
                }
                markers.add(
                        new RemoveAllMarker(
                                child, child.mSelectorsAndMergeRuleMarkers.getSelector()));
            }
        }
        return markers == null ? List.of() : markers;
    }

    @NotNull
    static NodeOperationType getEffectiveOperationType(@NotNull XmlElement element) {
        return element.getDocument()
                .originalNodeOperation
                .getOrDefault(element.getXml(), element.getOperationType());
    }

    /**
     * Moves {@code child} and its leading comments within this element to immediately before {@code
     * before}, or to the end if {@code before} is {@code null}.
     */
    void moveChildWithLeadingComments(@NotNull XmlElement child, @Nullable Node before) {
        List<Node> comments = getLeadingComments(child.getXml());
        if (before != null
                && (before.equals(child.getXml())
                        || (!comments.isEmpty() && before.equals(comments.get(0))))) {
            return;
        }
        for (Node comment : comments) {
            removeChild(comment);
            insertBefore(comment, before);
        }
        removeChild(child);
        insertBefore(child, before);
    }

    @NotNull
    static Node firstLeadingCommentOrSelf(@NotNull Node node) {
        List<Node> comments = getLeadingComments(node);
        return comments.isEmpty() ? node : comments.get(0);
    }

    private void recordAndFilterAddedSubtree(
            @NotNull XmlElement sourceElement,
            @NotNull Element importedElement,
            @NotNull MergingReport.Builder mergingReport,
            boolean recordActions) {
        if (sourceElement.mOriginFileType != mDocument.getFileType()) {
            importedElement.setUserData(
                    mDocument.getOriginFileTypeUserDataKey(),
                    sourceElement.mOriginFileType,
                    COPYING_USER_DATA_HANDLER);
        }
        if (sourceElement.hasExplicitNonLibraryMergeRule()) {
            importedElement.setUserData(
                    mDocument.getExplicitMergeRuleUserDataKey(),
                    Boolean.TRUE,
                    COPYING_USER_DATA_HANDLER);
        } else if (sourceElement.mOriginFileType != XmlDocument.Type.LIBRARY) {
            importedElement.setUserData(
                    mDocument.getExplicitMergeRuleUserDataKey(),
                    Boolean.FALSE,
                    COPYING_USER_DATA_HANDLER);
        }
        boolean isLibrary = sourceElement.getDocument().getFileType() == XmlDocument.Type.LIBRARY;
        boolean forceMergeNodeOp =
                isLibrary && !isLibraryNodeOperationAllowed(sourceElement.getType());
        ActionRecorder actionRecorder = mergingReport.getActionRecorder();
        boolean recordCurrentAndChildren =
                recordActions
                        && actionRecorder.recordSingleNodeAddedIfAbsent(
                                sourceElement, forceMergeNodeOp);

        for (XmlAttribute attribute : sourceElement.getAttributes()) {
            boolean stripDisallowedLibraryTools =
                    isLibrary
                            && isLibraryDisallowedToolsAttribute(
                                    sourceElement.getType(), attribute.getXml());
            boolean nonMergeable = attribute.isNonMergeableFromLowerPriorityNode();
            if (stripDisallowedLibraryTools || nonMergeable) {
                if (stripDisallowedLibraryTools) {
                    warnIgnoredLibraryToolsAttribute(sourceElement, attribute, mergingReport);
                }
                removeAttributeFromImportedElement(importedElement, attribute.getXml());
                if (nonMergeable && !stripDisallowedLibraryTools && recordActions) {
                    actionRecorder.recordAttributeAction(
                            attribute, Actions.ActionType.REJECTED, null);
                    attribute.warnIgnoredLowerPriorityAttribute(mergingReport);
                }
            } else if (recordCurrentAndChildren) {
                AttributeOperationType operationType =
                        isLibrary
                                ? AttributeOperationType.STRICT
                                : sourceElement.getAttributeOperationType(attribute.getName());
                actionRecorder.recordAttributeAction(
                        attribute, Actions.ActionType.ADDED, operationType);
            }
        }

        List<XmlElement> sourceChildren = sourceElement.getMergeableElements();
        List<Element> importedChildren = new ArrayList<>(sourceChildren.size());
        NodeList childNodes = importedElement.getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node child = childNodes.item(i);
            if (child instanceof Element) {
                importedChildren.add((Element) child);
            }
        }
        Preconditions.checkState(
                sourceChildren.size() == importedChildren.size(),
                "Imported element child count (%s) does not match source (%s)",
                importedChildren.size(),
                sourceChildren.size());

        for (int i = 0; i < sourceChildren.size(); i++) {
            XmlElement sourceChild = sourceChildren.get(i);
            Element importedChild = importedChildren.get(i);
            boolean isDisallowedLibraryRemoval = isLibraryDisallowedNodeRemovalElement(sourceChild);
            if (isDisallowedLibraryRemoval
                    || sourceChild.isIgnoredLibraryInstrumentation()
                    || sourceChild.getType().getMergeType() == MergeType.IGNORE
                    || !sourceChild.getType().canMergeWithLowerPriority(sourceChild)) {
                if (isDisallowedLibraryRemoval) {
                    warnIgnoredLibraryRemovalElement(sourceChild, mergingReport);
                }
                for (Node leadingComment : getLeadingComments(importedChild)) {
                    importedElement.removeChild(leadingComment);
                }
                importedElement.removeChild(importedChild);
            } else {
                if (sourceChild.mOriginFileType != sourceElement.mOriginFileType
                        && sourceChild.mOriginFileType == mDocument.getFileType()) {
                    importedChild.setUserData(
                            mDocument.getOriginFileTypeUserDataKey(),
                            sourceChild.mOriginFileType,
                            COPYING_USER_DATA_HANDLER);
                }
                recordAndFilterAddedSubtree(
                        sourceChild, importedChild, mergingReport, recordCurrentAndChildren);
            }
        }
    }

    public boolean isEquals(XmlElement otherNode) {
        return !compareTo(otherNode).isPresent();
    }

    /**
     * Returns a potentially null (if not present) selector decoration on this element.
     */
    @Nullable
    public Selector getSelector() {
        return mSelectorsAndMergeRuleMarkers.getSelector();
    }

    /**
     * Compares this element with another {@link XmlElement} ignoring all attributes belonging to
     * the {@link SdkConstants#TOOLS_URI} namespace.
     *
     * @param other the other element to compare against.
     * @return a {@link String} describing the differences between the two XML elements or {@link
     *     Optional#empty()} if they are equals.
     */
    @NotNull
    public Optional<String> compareTo(Object other) {

        if (!(other instanceof XmlElement)) {
            return Optional.of("Wrong type");
        }
        XmlElement otherNode = (XmlElement) other;

        // compare element names
        if (getXml().getNamespaceURI() != null) {
            if (!getXml().getLocalName().equals(otherNode.getXml().getLocalName())) {
                return Optional.of(
                        String.format("Element names do not match: %1$s versus %2$s",
                                getXml().getLocalName(),
                                otherNode.getXml().getLocalName()));
            }
            // compare element ns
            String thisNS = getXml().getNamespaceURI();
            String otherNS = otherNode.getXml().getNamespaceURI();
            if ((thisNS == null && otherNS != null)
                    || (thisNS != null && !thisNS.equals(otherNS))) {
                return Optional.of(
                        String.format(
                                "Element namespace names do not match: %1$s versus %2$s",
                                thisNS, otherNS));
            }
        } else {
            if (!getXml().getNodeName().equals(otherNode.getXml().getNodeName())) {
                return Optional.of(String.format("Element names do not match: %1$s versus %2$s",
                        getXml().getNodeName(),
                        otherNode.getXml().getNodeName()));
            }
        }

        // compare attributes, we do it twice to identify added/missing elements in both lists.
        Optional<String> message = checkAttributes(this, otherNode);
        if (message.isPresent()) {
            return message;
        }
        message = checkAttributes(otherNode, this);
        if (message.isPresent()) {
            return message;
        }

        // compare children
        @NotNull List<Node> expectedChildren = filterUninterestingNodes(getXml().getChildNodes());
        @NotNull List<Node> actualChildren = filterUninterestingNodes(otherNode.getXml().getChildNodes());
        int actualChildrenSize = actualChildren.size();
        int expectedChildrenSize = expectedChildren.size();
        if (expectedChildrenSize != actualChildrenSize) {

            if (expectedChildrenSize > actualChildren.size()) {
                // missing some.
                @NotNull List<String> missingChildrenNames =
                        Lists.transform(expectedChildren, NODE_TO_NAME);
                Lists.transform(actualChildren, NODE_TO_NAME).forEach(missingChildrenNames::remove);
                return Optional.of(
                        String.format(
                                "%1$s: Number of children do not match up: "
                                        + "expected %2$d versus %3$d at %4$s, missing %5$s",
                                getId(),
                                expectedChildrenSize,
                                actualChildren.size(),
                                otherNode.printPosition(),
                                Joiner.on(",").join(missingChildrenNames)));
            } else {
                // extra ones.
                @NotNull
                List<String> extraChildrenNames = Lists.transform(actualChildren, NODE_TO_NAME);
                Lists.transform(expectedChildren, NODE_TO_NAME).forEach(extraChildrenNames::remove);
                return Optional.of(
                        String.format(
                                "%1$s: Number of children do not match up: expected %2$d versus"
                                        + " %3$d at %4$s, extra elements found : %5$s",
                                getId(),
                                expectedChildrenSize,
                                actualChildrenSize,
                                otherNode.printPosition(),
                                Joiner.on(",").join(extraChildrenNames)));
            }
        }
        for (Node expectedChild : expectedChildren) {
            if (expectedChild.getNodeType() == Node.ELEMENT_NODE) {
                @NotNull
                XmlElement expectedChildNode =
                        new XmlElement((Element) expectedChild, mDocument, mOriginFileType);
                message = findAndCompareNode(otherNode, actualChildren, expectedChildNode);
                if (message.isPresent()) {
                    return message;
                }
            }
        }
        return Optional.empty();
    }

    private Optional<String> findAndCompareNode(
            @NotNull XmlElement otherElement,
            @NotNull List<Node> otherElementChildren,
            @NotNull XmlElement childNode) {

        Optional<String> message = Optional.empty();
        for (Node potentialNode : otherElementChildren) {
            if (potentialNode.getNodeType() == Node.ELEMENT_NODE) {
                @NotNull
                XmlElement otherChildNode =
                        new XmlElement(
                                (Element) potentialNode,
                                otherElement.getDocument(),
                                otherElement.mOriginFileType);
                if (childNode.getType() == otherChildNode.getType()) {
                    // check if this element uses a key.
                    if (childNode.getType().areMultipleDeclarationAllowed()
                            || childNode
                                    .getType()
                                    .getNodeKeyResolver()
                                    .getKeyAttributesNames()
                                    .isEmpty()) {
                        // no key, or multiple nodes with same key allowed...
                        // try all the other elements, if we find one equal, we are done.
                        message = childNode.compareTo(otherChildNode);
                        if (!message.isPresent()) {
                            return Optional.empty();
                        }
                    } else {
                        // key...
                        if (childNode.getKey() == null) {
                            // other key MUST also be null.
                            if (otherChildNode.getKey() == null) {
                                return childNode.compareTo(otherChildNode);
                            }
                        } else {
                            if (childNode.getKey().equals(otherChildNode.getKey())) {
                                return childNode.compareTo(otherChildNode);
                            }
                        }
                    }
                }
            }
        }
        return message.isPresent()
                ? message
                : Optional.of(String.format("Child %1$s not found in document %2$s",
                        childNode.getId(),
                        otherElement.printPosition()));
    }

    @NotNull
    private static List<Node> filterUninterestingNodes(@NotNull NodeList nodeList) {
        List<Node> interestingNodes = new ArrayList<>();
        for (int i = 0; i < nodeList.getLength(); i++) {
            Node node = nodeList.item(i);
            if (node.getNodeType() == Node.TEXT_NODE) {
                Text t = (Text) node;
                if (!t.getData().trim().isEmpty()) {
                    interestingNodes.add(node);
                }
            } else if (node.getNodeType() != Node.COMMENT_NODE) {
                interestingNodes.add(node);
            }

        }
        return interestingNodes;
    }

    private static Optional<String> checkAttributes(
            @NotNull XmlElement expected, @NotNull XmlElement actual) {

        for (XmlAttribute expectedAttr : expected.getAttributes()) {
            NodeName attributeName = expectedAttr.getName();
            if (attributeName.isInNamespace(SdkConstants.TOOLS_URI)) {
                continue;
            }
            Optional<XmlAttribute> actualAttr = actual.getAttribute(attributeName);
            if (actualAttr.isPresent()) {
                if (!expectedAttr.getValue().equals(actualAttr.get().getValue())) {
                    return Optional.of(
                            String.format(
                                    "Attribute %1$s does not match: %2$s versus %3$s at %4$s",
                                    expectedAttr.getId(),
                                    expectedAttr.getValue(),
                                    actualAttr.get().getValue(),
                                    actual.printPosition()));
                }
            } else {
                return Optional.of(String.format("Attribute %1$s not found at %2$s",
                        expectedAttr.getId(), actual.printPosition()));
            }
        }
        return Optional.empty();
    }

    @SuppressWarnings("SpellCheckingInspection")
    private Map<Element, XmlElement> initMergeableChildren() {
        Map<Element, XmlElement> mergeableNodes = new LinkedHashMap<>();
        NodeList nodeList = getXml().getChildNodes();
        for (int i = 0; i < nodeList.getLength(); i++) {
            Node node = nodeList.item(i);
            if (node instanceof Element) {
                XmlElement xmlElement =
                        Optional.ofNullable(mMergeableChildren.get(node))
                                .orElseGet(
                                        () ->
                                                new XmlElement(
                                                        (Element) node,
                                                        mDocument,
                                                        mOriginFileType));
                mergeableNodes.put(xmlElement.getXml(), xmlElement);
            }
        }
        return mergeableNodes;
    }

    /**
     * Returns all leading comments in the source xml before the node to be adopted.
     * @param nodeToBeAdopted node that will be added as a child to this node.
     */
    static List<Node> getLeadingComments(@NotNull Node nodeToBeAdopted) {
        @NotNull ImmutableList.Builder<Node> nodesToAdopt = new ImmutableList.Builder<>();
        Node previousSibling = nodeToBeAdopted.getPreviousSibling();
        while (previousSibling != null
                && (previousSibling.getNodeType() == Node.COMMENT_NODE
                || previousSibling.getNodeType() == Node.TEXT_NODE)) {
            // we really only care about comments.
            if (previousSibling.getNodeType() == Node.COMMENT_NODE) {
                nodesToAdopt.add(previousSibling);
            }
            previousSibling = previousSibling.getPreviousSibling();
        }
        return nodesToAdopt.build().reverse();
    }

    /** Creates and return deep clone of an XML element */
    public XmlElement clone() {
        Element node = (Element) getXml().cloneNode(true);
        return new XmlElement(node, getDocument(), mOriginFileType);
    }

    public Map<String, List<XmlElement>> getChildrenByTypeAndKey() {
        return getMergeableElements().stream()
                .filter(child -> !child.isIgnoredLibraryInstrumentation())
                .collect(
                        Collectors.groupingBy(
                                child -> child.getType() + child.getKey(),
                                LinkedHashMap::new,
                                Collectors.toList()));
    }

    static class ElementOperationsAndMergeRuleMarkers {

        @Nullable
        public NodeOperationType getNodeOperationType() {
            return mNodeOperationType;
        }

        @NotNull
        public Map<NodeName, AttributeOperationType> getAttributesOperationTypes() {
            return mAttributesOperationTypes;
        }

        @Nullable
        public Selector getSelector() {
            return mSelector;
        }

        @NotNull
        public List<OverrideLibrarySelector> getOverrideUsesSdkLibrarySelectors() {
            return mOverrideUsesSdkLibrarySelectors;
        }

        @Nullable private final NodeOperationType mNodeOperationType;

        // map of all tools related attributes keyed by target attribute name
        @NotNull private final Map<NodeName, AttributeOperationType> mAttributesOperationTypes;

        // optional selector declared on this xml element.
        @Nullable private final Selector mSelector;

        // optional list of libraries that we should ignore the minSdk version
        @NotNull private final List<OverrideLibrarySelector> mOverrideUsesSdkLibrarySelectors;

        public ElementOperationsAndMergeRuleMarkers(
                @Nullable NodeOperationType mNodeOperationType,
                @NotNull Map<NodeName, AttributeOperationType> mAttributesOperationTypes,
                @Nullable Selector mSelector,
                @NotNull List<OverrideLibrarySelector> mOverrideUsesSdkLibrarySelectors) {
            this.mNodeOperationType = mNodeOperationType;
            this.mAttributesOperationTypes = mAttributesOperationTypes;
            this.mSelector = mSelector;
            this.mOverrideUsesSdkLibrarySelectors = mOverrideUsesSdkLibrarySelectors;
        }
    }
}
