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

package com.android.manifmerger;

import static com.android.manifmerger.XmlElementMergeMapperKt.mapSingleDeclarationNodeTypes;

import com.android.SdkConstants;
import com.android.ide.common.blame.SourcePosition;
import com.android.utils.SdkUtils;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.w3c.dom.Attr;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.w3c.dom.UserDataHandler;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Merges {@code <processes>}-level and {@code <process>}-level {@code <allow-permission>} and
 * {@code <deny-permission>} directives while preserving Android's sequential {@code
 * ParsedProcessUtils} evaluation order and per-process scoping.
 */
final class ProcessesPermissionMerger {

    // Dedicated handler for cloned source positions that also survives importNode() across
    // documents (unlike XmlElement.COPYING_USER_DATA_HANDLER, which omits NODE_IMPORTED so
    // per-document origin and package metadata cannot leak across XmlDocuments).
    private static final UserDataHandler POSITION_COPYING_USER_DATA_HANDLER =
            new UserDataHandler() {
                @Override
                public void handle(short operation, String key, Object data, Node src, Node dst) {
                    if (dst != null
                            && (operation == NODE_CLONED
                                    || operation == NODE_RENAMED
                                    || operation == NODE_ADOPTED
                                    || operation == NODE_IMPORTED)) {
                        dst.setUserData(key, data, this);
                    }
                }
            };

    private ProcessesPermissionMerger() {}

    static boolean isProcessPermission(@NotNull XmlElement element) {
        ManifestModel.NodeTypes type = element.getType();
        return type == ManifestModel.NodeTypes.ALLOW_PERMISSION
                || type == ManifestModel.NodeTypes.DENY_PERMISSION;
    }

    static boolean hasDirectProcessPermissionChild(@NotNull XmlElement element) {
        for (XmlElement child : element.getMergeableElements()) {
            if (isProcessPermission(child)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the first leading comment (or element) of the first permission child in {@code
     * preExistingChildren}, or {@code null} if none exists.
     */
    @Nullable
    static Node findFirstPermissionAnchor(@NotNull List<XmlElement> preExistingChildren) {
        for (XmlElement existing : preExistingChildren) {
            if (isProcessPermission(existing)) {
                return XmlElement.firstLeadingCommentOrSelf(existing.getXml());
            }
        }
        return null;
    }

    /**
     * Merges {@code <processes>} children when either manifest declares {@code <processes>}-level
     * {@code <deny-permission>} or {@code <allow-permission>} directives.
     *
     * <p>Android's {@code ParsedProcessUtils.parseProcesses()} evaluates {@code <processes>}-level
     * permission tags sequentially into a running set inherited by every subsequent {@code
     * <process>}. To preserve exact per-process permission boundaries and repeated toggles across
     * merges without leaking permissions between unrelated processes, directives belonging to a
     * manifest with {@code <process>} entries are materialized onto each following {@code
     * <process>} in that manifest. Directives from a processless {@code <processes>} block act as
     * {@code <processes>}-wide wildcards that preserve overlay precedence across multi-overlay
     * merges.
     */
    static void merge(
            @NotNull XmlElement higherPriorityNode,
            @NotNull XmlElement lowerPriorityNode,
            @NotNull MergingReport.Builder mergingReport,
            @NotNull ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {
        List<XmlElement.RemoveAllMarker> preExistingRemoveAllMarkers =
                higherPriorityNode.snapshotRemoveAllMarkers();
        List<XmlElement> thisChildren = higherPriorityNode.getMergeableElements();
        boolean thisHasProcess = false;
        for (XmlElement child : thisChildren) {
            if (child.isA(ManifestModel.NodeTypes.PROCESS)) {
                NodeOperationType op = XmlElement.getEffectiveOperationType(child);
                if (op != NodeOperationType.REMOVE && op != NodeOperationType.REMOVE_ALL) {
                    thisHasProcess = true;
                    break;
                }
            }
        }

        List<XmlElement> lowerChildren = lowerPriorityNode.getMergeableElements();
        boolean lowerHasProcess = false;
        for (XmlElement lowerChild : lowerChildren) {
            if (lowerChild.isA(ManifestModel.NodeTypes.PROCESS)
                    && lowerChild.getType().canMergeWithLowerPriority(lowerChild)
                    && lowerChild.getOperationType() != NodeOperationType.REMOVE
                    && lowerChild.getOperationType() != NodeOperationType.REMOVE_ALL) {
                lowerHasProcess = true;
                break;
            }
        }

        if (!thisHasProcess && !lowerHasProcess) {
            Map<String, List<XmlElement>> higherPermsByTypeAndKey = new LinkedHashMap<>();
            for (XmlElement child : thisChildren) {
                if (!isProcessPermission(child)) {
                    continue;
                }
                if (!child.isPostValidationOnlyProcessesPermission()) {
                    NodeOperationType effectiveOp = XmlElement.getEffectiveOperationType(child);
                    if (effectiveOp == NodeOperationType.MERGE
                            || effectiveOp == NodeOperationType.REPLACE
                            || effectiveOp == NodeOperationType.STRICT) {
                        child.markWildcardProcessesPermission();
                    } else if (effectiveOp == NodeOperationType.REMOVE
                            || effectiveOp == NodeOperationType.REMOVE_ALL) {
                        child.markPostValidationOnlyProcessesPermission();
                    }
                }
                addPermissionToBucket(higherPermsByTypeAndKey, child);
            }
            Node insertionAnchor = findFirstPermissionAnchor(thisChildren);
            Set<Element> ignoredLowerChildren = Collections.newSetFromMap(new IdentityHashMap<>());
            List<XmlElement> deferredRemoveAllPerms = null;
            for (XmlElement lowerChild : lowerChildren) {
                processCancellationChecker.check();
                if (higherPriorityNode.shouldIgnore(
                        lowerChild, mergingReport, preExistingRemoveAllMarkers)) {
                    ignoredLowerChildren.add(lowerChild.getXml());
                    continue;
                }
                if (!isProcessPermission(lowerChild)) {
                    continue;
                }
                if (lowerChild.getOperationType() == NodeOperationType.REMOVE_ALL) {
                    if (deferredRemoveAllPerms == null) {
                        deferredRemoveAllPerms = new ArrayList<>();
                    }
                    deferredRemoveAllPerms.add(lowerChild);
                    continue;
                }
                mergeProcesslessPermission(
                        higherPriorityNode,
                        lowerChild,
                        higherPermsByTypeAndKey,
                        insertionAnchor,
                        mergingReport,
                        processCancellationChecker);
            }
            if (deferredRemoveAllPerms != null) {
                for (XmlElement lowerRemoveAll : deferredRemoveAllPerms) {
                    mergeProcesslessPermission(
                            higherPriorityNode,
                            lowerRemoveAll,
                            higherPermsByTypeAndKey,
                            insertionAnchor,
                            mergingReport,
                            processCancellationChecker);
                }
            }
            for (var entry :
                    mapNonPermissionProcessesChildren(
                            higherPriorityNode,
                            lowerPriorityNode,
                            ignoredLowerChildren,
                            processCancellationChecker,
                            mergingReport)) {
                var mapped = entry.getSecond();
                higherPriorityNode.mergeChild(
                        mapped.getFirst(),
                        mergingReport,
                        mapped.getSecond(),
                        processCancellationChecker);
            }
            return;
        }

        // Step 2.1: Materialize this document's <processes>-level permissions onto its own
        // <process> children while retaining rule markers / consumed permissions until after Step
        // 2.2 so lower-priority permissions can match against them.
        List<XmlElement> higherPreExistingWildcards = new ArrayList<>();
        Map<String, List<XmlElement>> thisActivePerms = new LinkedHashMap<>();
        List<XmlElement> thisConsumedPerms = new ArrayList<>();
        Map<String, List<XmlElement>> thisRuleOrWildcardPermsByTypeAndKey = new LinkedHashMap<>();
        Map<String, List<XmlElement>> thisAllPermsByTypeAndKey = new LinkedHashMap<>();
        for (XmlElement child : thisChildren) {
            if (isProcessPermission(child)) {
                NodeOperationType op = child.getOperationType();
                NodeOperationType effectiveOp = XmlElement.getEffectiveOperationType(child);
                boolean isPostValidationOnly = child.isPostValidationOnlyProcessesPermission();
                boolean isWildcard = child.isWildcardProcessesPermission();
                if (!isPostValidationOnly
                        && !thisHasProcess
                        && (effectiveOp == NodeOperationType.MERGE
                                || effectiveOp == NodeOperationType.REPLACE
                                || effectiveOp == NodeOperationType.STRICT)) {
                    child.markWildcardProcessesPermission();
                    isWildcard = true;
                }
                addPermissionToBucket(thisAllPermsByTypeAndKey, child);
                if (isExplicitRuleMarker(op)
                        || isWildcard
                        || (isPostValidationOnly
                                && higherPriorityNode
                                        .getDocument()
                                        .originalNodeOperation
                                        .containsKey(child.getXml()))) {
                    addPermissionToBucket(thisRuleOrWildcardPermsByTypeAndKey, child);
                }
                if (isPostValidationOnly) {
                    continue;
                }
                if (isWildcard) {
                    if (effectiveOp == NodeOperationType.MERGE
                            || effectiveOp == NodeOperationType.REPLACE
                            || effectiveOp == NodeOperationType.STRICT) {
                        higherPreExistingWildcards.add(child);
                    }
                } else if (effectiveOp == NodeOperationType.MERGE
                        || effectiveOp == NodeOperationType.REPLACE
                        || effectiveOp == NodeOperationType.STRICT) {
                    recordActiveProcessesPermission(thisActivePerms, child);
                    thisConsumedPerms.add(child);
                } else if (effectiveOp == NodeOperationType.REMOVE
                        || effectiveOp == NodeOperationType.REMOVE_ALL) {
                    thisConsumedPerms.add(child);
                }
            } else if (thisHasProcess && child.isA(ManifestModel.NodeTypes.PROCESS)) {
                NodeOperationType op = XmlElement.getEffectiveOperationType(child);
                if (op != NodeOperationType.REMOVE && op != NodeOperationType.REMOVE_ALL) {
                    materializeSameDocumentPermissionsOntoProcess(child, thisActivePerms);
                }
            }
        }

        // Step 2.2: Scan lowerPriorityNode in document order without mutating its DOM.
        Map<String, List<XmlElement>> lowerActivePerms = new LinkedHashMap<>();
        Map<Element, List<XmlElement>> lowerInheritedByProcess = new IdentityHashMap<>();
        List<XmlElement> lowerUnmatchedRemovalMarkers = new ArrayList<>();
        List<XmlElement> lowerPostValidationRules = new ArrayList<>();
        List<XmlElement> lowerWildcardsToAdd = new ArrayList<>();
        Set<Element> ignoredLowerChildren = Collections.newSetFromMap(new IdentityHashMap<>());
        List<XmlElement> deferredRemoveAllPerms = null;
        for (XmlElement lowerChild : lowerChildren) {
            processCancellationChecker.check();
            if (higherPriorityNode.shouldIgnore(
                    lowerChild, mergingReport, preExistingRemoveAllMarkers)) {
                ignoredLowerChildren.add(lowerChild.getXml());
                continue;
            }
            if (isProcessPermission(lowerChild)) {
                NodeOperationType lowerOp = lowerChild.getOperationType();
                if (lowerOp == NodeOperationType.REMOVE_ALL) {
                    if (deferredRemoveAllPerms == null) {
                        deferredRemoveAllPerms = new ArrayList<>();
                    }
                    deferredRemoveAllPerms.add(lowerChild);
                    continue;
                }
                Map<String, List<XmlElement>> targetMap =
                        (lowerOp == NodeOperationType.REMOVE
                                        || lowerOp == NodeOperationType.REMOVE_ALL)
                                ? thisAllPermsByTypeAndKey
                                : thisRuleOrWildcardPermsByTypeAndKey;
                boolean addedLowerWildcard = false;
                for (var pair :
                        mapProcessesPermission(
                                lowerChild, targetMap, processCancellationChecker, mergingReport)) {
                    XmlElement mappedLower = pair.getFirst();
                    Optional<XmlElement> matchOpt = pair.getSecond();
                    if (matchOpt.isEmpty()) {
                        if (lowerOp == NodeOperationType.REMOVE
                                || lowerOp == NodeOperationType.REMOVE_ALL) {
                            lowerUnmatchedRemovalMarkers.add(mappedLower);
                        } else if (!lowerHasProcess) {
                            lowerWildcardsToAdd.add(mappedLower);
                        } else {
                            recordActiveProcessesPermission(lowerActivePerms, mappedLower);
                            if (lowerOp == NodeOperationType.REPLACE
                                    || lowerOp == NodeOperationType.STRICT
                                    || !mappedLower.getAttributeOperations().isEmpty()) {
                                lowerPostValidationRules.add(mappedLower);
                            }
                        }
                    } else {
                        XmlElement higherMatch = matchOpt.get();
                        NodeOperationType effectiveOp =
                                higherPriorityNode.handleTwoElementsExistence(
                                        higherMatch,
                                        mappedLower,
                                        mergingReport,
                                        processCancellationChecker);
                        if (lowerOp == NodeOperationType.REMOVE
                                || lowerOp == NodeOperationType.REMOVE_ALL) {
                            continue;
                        }
                        if (effectiveOp == NodeOperationType.REMOVE
                                || effectiveOp == NodeOperationType.REPLACE) {
                            continue;
                        }
                        if (!lowerHasProcess) {
                            if (!higherMatch.isWildcardProcessesPermission()
                                    && !addedLowerWildcard) {
                                lowerWildcardsToAdd.add(lowerChild);
                                addedLowerWildcard = true;
                            }
                        } else {
                            // handleTwoElementsExistence already propagated lowerOp onto
                            // higherMatch, so skip duplicating mappedLower in
                            // lowerPostValidationRules. Record lowerChild rather than the
                            // feature-flag-cloned mappedLower so unmatched flags stay intact.
                            recordActiveProcessesPermission(lowerActivePerms, lowerChild);
                        }
                    }
                }
            } else if (lowerChild.isA(ManifestModel.NodeTypes.PROCESS)
                    && lowerChild.getOperationType() != NodeOperationType.REMOVE
                    && lowerChild.getOperationType() != NodeOperationType.REMOVE_ALL) {
                List<XmlElement> snapshot = new ArrayList<>();
                for (List<XmlElement> perms : lowerActivePerms.values()) {
                    snapshot.addAll(perms);
                }
                lowerInheritedByProcess.put(lowerChild.getXml(), snapshot);
            }
        }

        if (deferredRemoveAllPerms != null) {
            for (XmlElement lowerRemoveAll : deferredRemoveAllPerms) {
                for (var pair :
                        mapProcessesPermission(
                                lowerRemoveAll,
                                thisAllPermsByTypeAndKey,
                                processCancellationChecker,
                                mergingReport)) {
                    XmlElement mappedLower = pair.getFirst();
                    Optional<XmlElement> matchOpt = pair.getSecond();
                    if (matchOpt.isEmpty()) {
                        lowerUnmatchedRemovalMarkers.add(mappedLower);
                    } else {
                        higherPriorityNode.handleTwoElementsExistence(
                                matchOpt.get(),
                                mappedLower,
                                mergingReport,
                                processCancellationChecker);
                    }
                }
            }
        }

        // Step 2.3: Clean up consumed permissions from this <processes> block, keeping rule
        // markers only until PostValidator runs so they never leak onto lower-priority <process>
        // elements.
        XmlDocument higherDocument = higherPriorityNode.getDocument();
        for (XmlElement consumed : thisConsumedPerms) {
            NodeOperationType op = consumed.getOperationType();
            if (op == NodeOperationType.REPLACE
                    || op == NodeOperationType.STRICT
                    || op == NodeOperationType.REMOVE
                    || op == NodeOperationType.REMOVE_ALL
                    || !consumed.getAttributeOperations().isEmpty()
                    || higherDocument.originalNodeOperation.containsKey(consumed.getXml())) {
                consumed.markPostValidationOnlyProcessesPermission();
            } else {
                higherPriorityNode.removeChild(consumed);
            }
        }

        // Step 2.4: Add unmatched removal markers, lower post-validation rule markers, and
        // lower-priority wildcards.
        for (XmlElement removalMarker : lowerUnmatchedRemovalMarkers) {
            XmlElement addedRemoval = higherPriorityNode.addElement(removalMarker, mergingReport);
            copySubtreeSourcePositions(removalMarker.getXml(), addedRemoval.getXml());
            addedRemoval.markPostValidationOnlyProcessesPermission();
        }
        for (XmlElement lowerRule : lowerPostValidationRules) {
            XmlElement addedRule =
                    higherPriorityNode.addElementBeforeWithCommentsFrom(
                            lowerRule, null, null, mergingReport);
            copySubtreeSourcePositions(lowerRule.getXml(), addedRule.getXml());
            addedRule.markPostValidationOnlyProcessesPermission();
        }
        if (!lowerWildcardsToAdd.isEmpty()) {
            Node wildcardAnchor = findWildcardInsertionAnchor(higherPriorityNode);
            for (XmlElement lowerPerm : lowerWildcardsToAdd) {
                XmlElement added =
                        higherPriorityNode.addElementBeforeWithCommentsFrom(
                                lowerPerm, null, wildcardAnchor, mergingReport);
                copySubtreeSourcePositions(lowerPerm.getXml(), added.getXml());
                added.markWildcardProcessesPermission();
            }
        }

        // Step 2.5: Merge <process> and other non-permission children via standard node merging,
        // normalizing each lower <process> with its inherited <processes>-level permissions before
        // handleTwoElementsExistence / addElementBeforeWithCommentsFrom.
        Map<XmlElement, Element> preExistingPermByTouchedProcess = new LinkedHashMap<>();
        List<kotlin.Pair<XmlElement, Optional<XmlElement>>> deferredRemoveAllProcesses = null;
        for (var entry :
                mapNonPermissionProcessesChildren(
                        higherPriorityNode,
                        lowerPriorityNode,
                        ignoredLowerChildren,
                        processCancellationChecker,
                        mergingReport)) {
            XmlElement originalLowerChild = entry.getFirst();
            XmlElement lowerChild = entry.getSecond().getFirst();
            Optional<XmlElement> matchingNode = entry.getSecond().getSecond();
            processCancellationChecker.check();
            if (lowerChild.isA(ManifestModel.NodeTypes.PROCESS)) {
                if (lowerChild.getOperationType() == NodeOperationType.REMOVE_ALL) {
                    if (deferredRemoveAllProcesses == null) {
                        deferredRemoveAllProcesses = new ArrayList<>();
                    }
                    deferredRemoveAllProcesses.add(entry.getSecond());
                    continue;
                }
                List<XmlElement> inherited =
                        lowerInheritedByProcess.getOrDefault(
                                originalLowerChild.getXml(), Collections.emptyList());
                XmlElement effectiveLowerProcess =
                        inherited.isEmpty()
                                ? lowerChild
                                : cloneProcessWithInheritedPermissions(
                                        lowerChild, originalLowerChild, inherited);
                if (matchingNode.isEmpty()) {
                    XmlElement addedProcess =
                            higherPriorityNode.addElementBeforeWithCommentsFrom(
                                    effectiveLowerProcess, originalLowerChild, null, mergingReport);
                    copySubtreeSourcePositions(
                            effectiveLowerProcess.getXml(), addedProcess.getXml());
                    NodeOperationType op = addedProcess.getOperationType();
                    if (op != NodeOperationType.REMOVE && op != NodeOperationType.REMOVE_ALL) {
                        preExistingPermByTouchedProcess.put(addedProcess, null);
                    }
                } else {
                    XmlElement higherProcess = matchingNode.get();
                    Element preExistingPerm = findFirstPermissionElement(higherProcess);
                    NodeOperationType effectiveOp =
                            higherPriorityNode.handleTwoElementsExistence(
                                    higherProcess,
                                    effectiveLowerProcess,
                                    mergingReport,
                                    processCancellationChecker);
                    if (effectiveOp == NodeOperationType.MERGE) {
                        preExistingPermByTouchedProcess.put(higherProcess, preExistingPerm);
                    }
                }
            } else {
                higherPriorityNode.mergeChild(
                        lowerChild, mergingReport, matchingNode, processCancellationChecker);
            }
        }

        if (deferredRemoveAllProcesses != null) {
            for (var pair : deferredRemoveAllProcesses) {
                higherPriorityNode.mergeChild(
                        pair.getFirst(),
                        mergingReport,
                        pair.getSecond(),
                        processCancellationChecker);
            }
        }

        // Step 2.6: Ensure higher-priority wildcards from processless overlays override any
        // conflicting lower-priority permission newly introduced into touched/added <process>
        // elements without overriding pre-existing higher-priority <process>-level permissions.
        if (!higherPreExistingWildcards.isEmpty()) {
            for (Map.Entry<XmlElement, Element> entry :
                    preExistingPermByTouchedProcess.entrySet()) {
                for (XmlElement wildcard : higherPreExistingWildcards) {
                    applyHigherWildcardToProcessIfNeeded(
                            entry.getKey(), wildcard, entry.getValue());
                }
            }
        }
    }

    private static void mergeProcesslessPermission(
            @NotNull XmlElement higherPriorityNode,
            @NotNull XmlElement lowerChild,
            @NotNull Map<String, List<XmlElement>> higherPermsByTypeAndKey,
            @Nullable Node insertionAnchor,
            @NotNull MergingReport.Builder mergingReport,
            @NotNull ManifestMerger2.ProcessCancellationChecker processCancellationChecker) {
        for (var pair :
                mapProcessesPermission(
                        lowerChild,
                        higherPermsByTypeAndKey,
                        processCancellationChecker,
                        mergingReport)) {
            XmlElement mappedLower = pair.getFirst();
            Optional<XmlElement> matchOpt = pair.getSecond();
            if (matchOpt.isEmpty()) {
                XmlElement added =
                        higherPriorityNode.addElementBefore(
                                mappedLower, insertionAnchor, mergingReport);
                copySubtreeSourcePositions(mappedLower.getXml(), added.getXml());
                NodeOperationType addedOp = added.getOperationType();
                if (addedOp == NodeOperationType.MERGE
                        || addedOp == NodeOperationType.REPLACE
                        || addedOp == NodeOperationType.STRICT) {
                    added.markWildcardProcessesPermission();
                } else if (addedOp == NodeOperationType.REMOVE
                        || addedOp == NodeOperationType.REMOVE_ALL) {
                    added.markPostValidationOnlyProcessesPermission();
                }
            } else {
                higherPriorityNode.handleTwoElementsExistence(
                        matchOpt.get(), mappedLower, mergingReport, processCancellationChecker);
            }
        }
    }

    @NotNull
    private static Element cloneElementPreservingPositions(@NotNull Element source) {
        Element cloned = (Element) source.cloneNode(true);
        copySubtreeSourcePositions(source, cloned);
        return cloned;
    }

    static void copySubtreeSourcePositions(@NotNull Element source, @NotNull Element target) {
        SourcePosition elementPos = XmlDocument.getNodePosition(source);
        if (!SourcePosition.UNKNOWN.equals(elementPos)) {
            target.setUserData(
                    XmlDocument.CLONED_SOURCE_POSITION_USER_DATA_KEY,
                    elementPos,
                    POSITION_COPYING_USER_DATA_HANDLER);
        }
        NamedNodeMap sourceAttrs = source.getAttributes();
        for (int i = 0; i < sourceAttrs.getLength(); i++) {
            Attr sourceAttr = (Attr) sourceAttrs.item(i);
            SourcePosition attrPos = XmlDocument.getNodePosition(sourceAttr);
            if (SourcePosition.UNKNOWN.equals(attrPos)) {
                continue;
            }
            Attr targetAttr =
                    sourceAttr.getNamespaceURI() != null
                            ? target.getAttributeNodeNS(
                                    sourceAttr.getNamespaceURI(), sourceAttr.getLocalName())
                            : target.getAttributeNode(sourceAttr.getName());
            if (targetAttr != null) {
                targetAttr.setUserData(
                        XmlDocument.CLONED_SOURCE_POSITION_USER_DATA_KEY,
                        attrPos,
                        POSITION_COPYING_USER_DATA_HANDLER);
            }
        }
        NodeList sourceChildren = source.getChildNodes();
        NodeList targetChildren = target.getChildNodes();
        int count = Math.min(sourceChildren.getLength(), targetChildren.getLength());
        for (int i = 0; i < count; i++) {
            Node srcChild = sourceChildren.item(i);
            Node dstChild = targetChildren.item(i);
            if (srcChild instanceof Element && dstChild instanceof Element) {
                copySubtreeSourcePositions((Element) srcChild, (Element) dstChild);
            }
        }
    }

    private static void stripNodeOperationAndSelectorAttributes(@NotNull Element element) {
        NamedNodeMap attrs = element.getAttributes();
        for (int i = attrs.getLength() - 1; i >= 0; i--) {
            Attr attr = (Attr) attrs.item(i);
            if (!SdkConstants.TOOLS_URI.equals(attr.getNamespaceURI())) {
                continue;
            }
            String localName = attr.getLocalName();
            if (localName != null
                    && (localName.equals(NodeOperationType.NODE_LOCAL_NAME)
                            || localName.equals(Selector.SELECTOR_LOCAL_NAME)
                            || XmlElement.ATTRIBUTE_OPERATION_CONSTANT_NAMES.contains(
                                    SdkUtils.xmlNameToConstantName(localName)))) {
                element.removeAttributeNode(attr);
            }
        }
    }

    private static boolean isPlainMergeWildcard(@NotNull XmlElement element) {
        return element.isWildcardProcessesPermission()
                && !isExplicitRuleMarker(element.getOperationType())
                && !element.isPostValidationOnlyProcessesPermission();
    }

    private static boolean isExplicitRuleMarker(@NotNull NodeOperationType op) {
        return op == NodeOperationType.REMOVE
                || op == NodeOperationType.REMOVE_ALL
                || op == NodeOperationType.REPLACE
                || op == NodeOperationType.STRICT;
    }

    private static void addPermissionToBucket(
            @NotNull Map<String, List<XmlElement>> map, @NotNull XmlElement perm) {
        String bucketKey = perm.getType() + perm.getKey();
        List<XmlElement> bucket = map.computeIfAbsent(bucketKey, k -> new ArrayList<>());
        if (isExplicitRuleMarker(perm.getOperationType())) {
            int insertIndex = 0;
            while (insertIndex < bucket.size()
                    && isExplicitRuleMarker(bucket.get(insertIndex).getOperationType())) {
                insertIndex++;
            }
            bucket.add(insertIndex, perm);
        } else {
            bucket.add(perm);
        }
    }

    private static boolean isUnmatchedRemovalSelector(
            @NotNull XmlElement candidate, @NotNull XmlElement lowerChild) {
        NodeOperationType op = candidate.getOperationType();
        if (op != NodeOperationType.REMOVE && op != NodeOperationType.REMOVE_ALL) {
            return false;
        }
        NodeOperationType effectiveOp = XmlElement.getEffectiveOperationType(candidate);
        return (effectiveOp == NodeOperationType.REMOVE
                        || effectiveOp == NodeOperationType.REMOVE_ALL)
                && candidate.getSelector() != null
                && !candidate.getSelector().appliesTo(lowerChild);
    }

    @NotNull
    private static Optional<XmlElement> firstChildOfType(
            @NotNull Map<String, List<XmlElement>> permsByTypeAndKey,
            @NotNull ManifestModel.NodeTypes type,
            @NotNull XmlElement lowerChild) {
        for (List<XmlElement> bucket : permsByTypeAndKey.values()) {
            for (XmlElement candidate : bucket) {
                if (candidate.isA(type) && !isUnmatchedRemovalSelector(candidate, lowerChild)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    @NotNull
    private static Collection<kotlin.Pair<XmlElement, Optional<XmlElement>>> mapProcessesPermission(
            @NotNull XmlElement lowerChild,
            @NotNull Map<String, List<XmlElement>> higherPermsByTypeAndKey,
            @NotNull ManifestMerger2.ProcessCancellationChecker processCancellationChecker,
            @NotNull MergingReport.Builder mergingReport) {
        List<XmlElement> bucket =
                higherPermsByTypeAndKey.get(lowerChild.getType() + lowerChild.getKey());
        if (bucket != null) {
            // Skip REMOVE/REMOVE_ALL markers whose tools:selector does not apply to lowerChild (so
            // non-matching selectors do not merge and delete lowerChild during post-validation),
            // and skip plain-MERGE wildcards when feature-flag presence differs (preserving both in
            // order while still matching same-flag-state wildcards to check non-key attributes).
            boolean isLowerMerge = lowerChild.getOperationType() == NodeOperationType.MERGE;
            boolean lowerFlagged = lowerChild.hasFeatureFlag();
            List<XmlElement> filtered = null;
            for (int i = 0; i < bucket.size(); i++) {
                XmlElement candidate = bucket.get(i);
                boolean mismatchedWildcardFlag =
                        isLowerMerge
                                && isPlainMergeWildcard(candidate)
                                && candidate.hasFeatureFlag() != lowerFlagged;
                if (isUnmatchedRemovalSelector(candidate, lowerChild) || mismatchedWildcardFlag) {
                    if (filtered == null) {
                        filtered = new ArrayList<>(bucket.subList(0, i));
                    }
                } else if (filtered != null) {
                    filtered.add(candidate);
                }
            }
            if (filtered != null) {
                bucket = filtered;
            }
        }
        if (bucket == null || bucket.isEmpty()) {
            if (lowerChild.getKey() == null) {
                Optional<XmlElement> firstOfType =
                        firstChildOfType(higherPermsByTypeAndKey, lowerChild.getType(), lowerChild);
                return Collections.singletonList(new kotlin.Pair<>(lowerChild, firstOfType));
            }
            return Collections.singletonList(new kotlin.Pair<>(lowerChild, Optional.empty()));
        }
        Set<kotlin.Pair<XmlElement, Optional<XmlElement>>> mapped =
                mapSingleDeclarationNodeTypes(
                        lowerChild, bucket, processCancellationChecker, mergingReport);
        for (var pair : mapped) {
            if (pair.getFirst() != lowerChild) {
                copySubtreeSourcePositions(lowerChild.getXml(), pair.getFirst().getXml());
            }
        }
        return mapped;
    }

    @NotNull
    private static List<kotlin.Pair<XmlElement, kotlin.Pair<XmlElement, Optional<XmlElement>>>>
            mapNonPermissionProcessesChildren(
                    @NotNull XmlElement higherPriorityNode,
                    @NotNull XmlElement lowerPriorityNode,
                    @NotNull Set<Element> ignoredLowerChildren,
                    @NotNull ManifestMerger2.ProcessCancellationChecker processCancellationChecker,
                    @NotNull MergingReport.Builder mergingReport) {
        Map<String, List<XmlElement>> higherByKey = new LinkedHashMap<>();
        List<XmlElement> higherChildren = higherPriorityNode.getMergeableElements();
        for (XmlElement child : higherChildren) {
            if (!isProcessPermission(child) && !child.isIgnoredLibraryInstrumentation()) {
                higherByKey
                        .computeIfAbsent(child.getType() + child.getKey(), k -> new ArrayList<>())
                        .add(child);
            }
        }
        List<kotlin.Pair<XmlElement, kotlin.Pair<XmlElement, Optional<XmlElement>>>> result =
                new ArrayList<>();
        for (XmlElement lowerChild : lowerPriorityNode.getMergeableElements()) {
            processCancellationChecker.check();
            if (isProcessPermission(lowerChild)
                    || lowerChild.isIgnoredLibraryInstrumentation()
                    || ignoredLowerChildren.contains(lowerChild.getXml())) {
                continue;
            }
            List<XmlElement> higherBucket =
                    higherByKey.get(lowerChild.getType() + lowerChild.getKey());
            if (higherBucket == null || higherBucket.isEmpty()) {
                Optional<XmlElement> matchingNode = Optional.empty();
                if (lowerChild.getKey() == null) {
                    for (XmlElement higherChild : higherChildren) {
                        if (!isProcessPermission(higherChild)
                                && higherChild.isA(lowerChild.getType())) {
                            matchingNode = Optional.of(higherChild);
                            break;
                        }
                    }
                }
                result.add(
                        new kotlin.Pair<>(lowerChild, new kotlin.Pair<>(lowerChild, matchingNode)));
            } else if (lowerChild.getType().areMultipleDeclarationAllowed()) {
                result.add(
                        new kotlin.Pair<>(
                                lowerChild,
                                new kotlin.Pair<>(lowerChild, Optional.of(higherBucket.get(0)))));
            } else {
                for (var mapped :
                        mapSingleDeclarationNodeTypes(
                                lowerChild,
                                higherBucket,
                                processCancellationChecker,
                                mergingReport)) {
                    if (mapped.getFirst() != lowerChild) {
                        copySubtreeSourcePositions(lowerChild.getXml(), mapped.getFirst().getXml());
                    }
                    result.add(new kotlin.Pair<>(lowerChild, mapped));
                }
            }
        }
        return result;
    }

    private static void recordActiveProcessesPermission(
            @NotNull Map<String, List<XmlElement>> activePerms, @NotNull XmlElement permElement) {
        String key = permElement.getKey();
        if (key == null) {
            return;
        }
        if (!permElement.hasFeatureFlag()) {
            List<XmlElement> list = new ArrayList<>(1);
            list.add(permElement);
            activePerms.put(key, list);
        } else {
            List<XmlElement> list = activePerms.computeIfAbsent(key, k -> new ArrayList<>());
            FeatureFlag flag = permElement.featureFlag();
            list.removeIf(existing -> Objects.equals(existing.featureFlag(), flag));
            list.add(permElement);
        }
    }

    @Nullable
    private static Node findWildcardInsertionAnchor(@NotNull XmlElement higherPriorityNode) {
        for (XmlElement existing : higherPriorityNode.getMergeableElements()) {
            if (existing.isPostValidationOnlyProcessesPermission()) {
                continue;
            }
            if (existing.isWildcardProcessesPermission()
                    || existing.isA(ManifestModel.NodeTypes.PROCESS)) {
                return XmlElement.firstLeadingCommentOrSelf(existing.getXml());
            }
        }
        return null;
    }

    private static boolean hasUnflaggedDirectPermission(
            @NotNull XmlElement processElement, @NotNull String permKey) {
        for (XmlElement child : processElement.getMergeableElements()) {
            NodeOperationType op = XmlElement.getEffectiveOperationType(child);
            if (isProcessPermission(child)
                    && op != NodeOperationType.REMOVE
                    && op != NodeOperationType.REMOVE_ALL
                    && permKey.equals(child.getKey())
                    && !child.hasFeatureFlag()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMatchingPermission(
            @NotNull XmlElement processElement, @NotNull XmlElement permElement) {
        String permKey = permElement.getKey();
        if (permKey == null) {
            return false;
        }
        for (XmlElement child : processElement.getMergeableElements()) {
            NodeOperationType op = XmlElement.getEffectiveOperationType(child);
            if (isProcessPermission(child)
                    && op != NodeOperationType.REMOVE
                    && op != NodeOperationType.REMOVE_ALL
                    && permKey.equals(child.getKey())
                    && child.getType() == permElement.getType()
                    && Objects.equals(child.featureFlag(), permElement.featureFlag())) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static Node findFirstPermissionOrFirstChildAnchor(@NotNull XmlElement processElement) {
        List<XmlElement> children = processElement.getMergeableElements();
        for (XmlElement child : children) {
            if (isProcessPermission(child)) {
                return XmlElement.firstLeadingCommentOrSelf(child.getXml());
            }
        }
        return children.isEmpty()
                ? null
                : XmlElement.firstLeadingCommentOrSelf(children.get(0).getXml());
    }

    private static void materializeSameDocumentPermissionsOntoProcess(
            @NotNull XmlElement processElement,
            @NotNull Map<String, List<XmlElement>> activePerms) {
        if (activePerms.isEmpty()) {
            return;
        }
        Node anchor = findFirstPermissionOrFirstChildAnchor(processElement);
        for (Map.Entry<String, List<XmlElement>> entry : activePerms.entrySet()) {
            if (hasUnflaggedDirectPermission(processElement, entry.getKey())) {
                continue;
            }
            for (XmlElement perm : entry.getValue()) {
                if (hasMatchingPermission(processElement, perm)) {
                    continue;
                }
                Element cloned = cloneElementPreservingPositions(perm.getXml());
                stripNodeOperationAndSelectorAttributes(cloned);
                processElement.insertBefore(cloned, anchor, perm.getOriginFileType());
            }
        }
    }

    @NotNull
    private static XmlElement cloneProcessWithInheritedPermissions(
            @NotNull XmlElement mappedLowerProcess,
            @NotNull XmlElement originalLowerProcess,
            @NotNull List<XmlElement> inherited) {
        Element clonedElement = cloneElementPreservingPositions(mappedLowerProcess.getXml());
        if (mappedLowerProcess != originalLowerProcess) {
            copySubtreeSourcePositions(originalLowerProcess.getXml(), clonedElement);
        }
        XmlElement clonedProcess =
                new XmlElement(
                        clonedElement,
                        mappedLowerProcess.getDocument(),
                        mappedLowerProcess.getOriginFileType());
        Node anchor = findFirstPermissionOrFirstChildAnchor(clonedProcess);
        for (XmlElement perm : inherited) {
            String permKey = perm.getKey();
            if (permKey == null
                    || hasUnflaggedDirectPermission(originalLowerProcess, permKey)
                    || hasMatchingPermission(clonedProcess, perm)) {
                continue;
            }
            Element permClone = cloneElementPreservingPositions(perm.getXml());
            stripNodeOperationAndSelectorAttributes(permClone);
            clonedProcess.insertBefore(permClone, anchor, perm.getOriginFileType());
        }
        return clonedProcess;
    }

    @Nullable
    private static Element findFirstPermissionElement(@NotNull XmlElement processElement) {
        for (XmlElement child : processElement.getMergeableElements()) {
            if (isProcessPermission(child)) {
                return child.getXml();
            }
        }
        return null;
    }

    private static void applyHigherWildcardToProcessIfNeeded(
            @NotNull XmlElement processElement,
            @NotNull XmlElement wildcardPerm,
            @Nullable Element preExistingPermElement) {
        String permKey = wildcardPerm.getKey();
        if (permKey == null) {
            return;
        }
        XmlElement lastPermForKey = null;
        boolean seenPreExisting = false;
        for (XmlElement child : processElement.getMergeableElements()) {
            if (preExistingPermElement != null && child.getXml() == preExistingPermElement) {
                seenPreExisting = true;
            }
            NodeOperationType op = XmlElement.getEffectiveOperationType(child);
            if (!isProcessPermission(child)
                    || op == NodeOperationType.REMOVE
                    || op == NodeOperationType.REMOVE_ALL
                    || !permKey.equals(child.getKey())) {
                continue;
            }
            if (!seenPreExisting) {
                lastPermForKey = child;
            } else if (child.getType() == wildcardPerm.getType() && child.isEquals(wildcardPerm)) {
                return;
            }
        }
        if (lastPermForKey == null) {
            // No lower-priority child override was introduced for this permission, so pre-existing
            // higher-priority <process> permissions remain intact and processes without overrides
            // inherit the <processes>-level wildcard naturally.
            return;
        }
        if (lastPermForKey.getType() == wildcardPerm.getType()
                && lastPermForKey.isEquals(wildcardPerm)) {
            return;
        }
        Element cloned = cloneElementPreservingPositions(wildcardPerm.getXml());
        stripNodeOperationAndSelectorAttributes(cloned);
        if (preExistingPermElement == null) {
            processElement.appendChild(cloned, wildcardPerm.getOriginFileType());
        } else {
            processElement.insertBefore(
                    cloned,
                    XmlElement.firstLeadingCommentOrSelf(preExistingPermElement),
                    wildcardPerm.getOriginFileType());
        }
    }
}
