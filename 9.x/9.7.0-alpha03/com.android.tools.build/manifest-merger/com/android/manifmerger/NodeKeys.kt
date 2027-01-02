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
@file:JvmName("NodeKeys")

package com.android.manifmerger

import com.android.manifmerger.ManifestModel.NodeTypes
import com.android.manifmerger.XmlNode.NodeKey
import org.w3c.dom.Element

/*
 * Computes the [NodeKey] that identifies a manifest element across the documents being merged.
 *
 * An element's id is its tag name, followed by `#<key>` when its [NodeTypes] key resolver returns a
 * non-empty key, followed by `#<featureFlag>` when the element has an `android:featureFlag`
 * attribute. Merge records and lint's blame lookup depend on this format, so it must stay stable.
 */

/** Returns the [NodeTypes] of [element], ignoring any namespace prefix. */
internal fun nodeTypeOf(element: Element, model: DocumentModel<NodeTypes>): NodeTypes =
  model.fromXmlSimpleName(element.nodeName.substringAfter(':'))

/**
 * Returns the key that distinguishes [element] from siblings of the same type, or null if there can
 * be only one element of this type.
 */
internal fun nodeKeyOf(element: Element, type: NodeTypes): String? =
  type.nodeKeyResolver.getKey(element)

/** Returns the id of [element], which has the given [type]. */
internal fun nodeIdOf(element: Element, type: NodeTypes): NodeKey =
  nodeIdOf(element, nodeKeyOf(element, type))

/** Returns the id of [element] using a pre-resolved [key]. */
internal fun nodeIdOf(element: Element, key: String?): NodeKey {
  val id = StringBuilder(XmlNode.unwrapName(element).toString())
  if (!key.isNullOrEmpty()) {
    id.append('#').append(key)
  }
  element.getAttributeNodeNS(FeatureFlag.NAMESPACE_URI, FeatureFlag.ATTRIBUTE_NAME)?.let {
    id.append('#').append(FeatureFlag.from(it.value).attributeValue)
  }
  return NodeKey(id.toString())
}

/** Returns the id of [element], resolving its [NodeTypes] from [model]. */
internal fun nodeIdOf(element: Element, model: DocumentModel<NodeTypes>): NodeKey =
  nodeIdOf(element, nodeTypeOf(element, model))
