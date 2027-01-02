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

import org.jetbrains.annotations.NotNull;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Reorders merged {@code <memory-budget>} siblings so broader clauses precede narrower ones while
 * keeping higher-priority declarations after lower-priority ones on incomparable pairs.
 */
final class MemoryBudgetOrdering {

    private MemoryBudgetOrdering() {}

    /**
     * Reorders {@code <memory-budget>} siblings inside {@code parent} after a multi-manifest merge
     * so that broader clauses precede narrower clauses (satisfying {@code aapt2}'s {@code
     * CorrectlyOrderedMemoryBudgets}) while placing higher-priority declarations after
     * lower-priority ones on incomparable pairs so higher priority wins under Android's
     * last-applicable-clause evaluation.
     */
    static void reorder(
            @NotNull XmlElement parent,
            @NotNull List<XmlElement> preExistingBudgets,
            @NotNull List<XmlElement> addedLowerPriorityBudgets) {
        int n = addedLowerPriorityBudgets.size() + preExistingBudgets.size();
        List<XmlElement> ordered = new ArrayList<>(n);
        ordered.addAll(addedLowerPriorityBudgets);
        ordered.addAll(preExistingBudgets);

        ManifestModel.MemoryBudgetSelector[] selectors = new ManifestModel.MemoryBudgetSelector[n];
        for (int i = 0; i < n; i++) {
            selectors[i] = ManifestModel.MemoryBudgetSelector.fromElement(ordered.get(i).getXml());
        }

        List<List<Integer>> edges = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            edges.add(new ArrayList<>());
        }
        int[] indegree = new int[n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i != j
                        && selectors[i].shadows(selectors[j])
                        && !selectors[j].shadows(selectors[i])) {
                    edges.get(i).add(j);
                    indegree[j]++;
                }
            }
        }

        PriorityQueue<Integer> ready = new PriorityQueue<>();
        for (int i = 0; i < n; i++) {
            if (indegree[i] == 0) {
                ready.add(i);
            }
        }
        List<XmlElement> sorted = new ArrayList<>(n);
        while (!ready.isEmpty()) {
            int u = ready.poll();
            sorted.add(ordered.get(u));
            for (int v : edges.get(u)) {
                if (--indegree[v] == 0) {
                    ready.add(v);
                }
            }
        }
        if (sorted.size() != n) {
            return;
        }

        Set<Element> budgetElements = Collections.newSetFromMap(new IdentityHashMap<>());
        for (XmlElement budget : ordered) {
            budgetElements.add(budget.getXml());
        }
        Node insertionRef = null;
        for (Node next =
                        preExistingBudgets
                                .get(preExistingBudgets.size() - 1)
                                .getXml()
                                .getNextSibling();
                next != null;
                next = next.getNextSibling()) {
            if (next instanceof Element && !budgetElements.contains(next)) {
                insertionRef = XmlElement.firstLeadingCommentOrSelf(next);
                break;
            }
        }

        for (XmlElement budget : sorted) {
            parent.moveChildWithLeadingComments(budget, insertionRef);
        }
    }
}
