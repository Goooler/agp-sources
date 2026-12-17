/*
 * Copyright (C) 2025 The Android Open Source Project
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
package com.android.ide.common.r8

import java.io.File
import java.io.InputStream
import java.util.function.Consumer
import kotlin.text.contains

/**
 * Detects global options which should not be used in consumer keep rules.
 *
 * The custom filtering/detection logic in this class is planned to be replaced by logic built into R8, which is more robust in rule parsing
 * / exception generation. See b/437139566.
 */
object ConsumerRuleGlobalGuardian {

  /** Global keep options are not allowed in consumer rules, regardless of arguments */
  fun isBannedOption(optionName: String): Boolean {
    when (optionName) {
      "dontoptimize",
      "dontobfuscate",
      "dontshrink",
      "dontrepackage",
      "include",
      "basedirectory",
      "injars",
      "outjars",
      "libraryjars",
      "renamesourcefileattribute",
      "printblastradius",
      "printconfiguration",
      "printmapping",
      "printusage",
      "printseeds",
      "dump",
      "processkotlinnullchecks",
      "allowaccessmodification",
      "overloadaggressively",
      "ignorewarnings",
      "addconfigurationdebugging",
      "applymapping",
      "obfuscationdictionary",
      "classobfuscationdictionary",
      "packageobfuscationdictionary" -> return true
    }
    return false
  }

  /** Global keep options which are not allowed in consumer rules without package argument */
  fun isBannedOptionWithoutPackageArg(optionName: String): Boolean {
    when (optionName) {
      "repackageclasses",
      "flattenpackagehierarchy" -> return true
    }
    return false
  }

  class BannedLinePattern
  @JvmOverloads
  constructor(
    val requiresArgumentInConsumerRules: Boolean,
    val option: String,
    val startIndex: Int = 0,
    val endIndex: Int = 0,
    val displayOption: String = "-$option",
  ) {
    fun asExceptionMessage(isDynamicFeature: Boolean, path: String): String {
      val baseMessage =
        if (isDynamicFeature) {
          // Avoid term "consumerProguardFile" in feature modules, since that's not
          // the api where they're specified.
          "Global keep option $displayOption was specified in $path. "
        } else {
          "Global keep option $displayOption was specified as a consumerProguardFile in $path. "
        }
      return baseMessage +
        if (isBannedOption(option)) {
          if (isDynamicFeature) {
            "It should not be specified in this module. It can be specified in the base" + " module instead."
          } else {
            "It should not be used in a consumer configuration file."
          }
        } else { // banned due to missing arguments
          if (isDynamicFeature) {
            "It should not be specified in this module without specifying a package. Add" +
              " a package scope, or specify this option in the base module instead."
          } else {
            "It should not be used in a consumer configuration file without specifying a" + " package."
          }
        }
    }
  }

  private data class OptionToken(
    val name: String,
    val startIndex: Int,
    val endIndex: Int,
    var directiveEndIndex: Int = endIndex,
    var hasValidPackageArg: Boolean? = null,
    val displayOption: String = "-$name",
  )

  private enum class ClassSpecState {
    /** Top-level between options: `@` is an include shorthand (`-include`). */
    NONE,
    /** Inside a class-specification header before `class`, `interface`, `enum`, or `@interface`. */
    EXPECTING_CLASS_TYPE,
    /** Immediately after un-negated `@` in a class-spec header, before `interface` or an annotation name. */
    EXPECTING_CLASS_TYPE_ANNOTATION,
    /** Immediately after `@!` in a class-spec header, waiting for the negated annotation name. */
    EXPECTING_CLASS_TYPE_ANNOTATION_NAME,
    /** Immediately after `!@` in a class-spec header, before `interface` (negated `@interface`) or an annotation name. */
    EXPECTING_NEGATED_AT_INTERFACE,
    /** Immediately after the class type or `,`, before a class-name token is parsed. */
    EXPECTING_CLASS_NAME,
    /** After a class-name token, before `,`, `extends`/`implements`, `{`, or the next option. */
    AFTER_CLASS_NAME,
    /** Immediately after `extends` or `implements`, where inheritance `@Annotation` filters may precede the supertype name. */
    EXPECTING_INHERITANCE_CLASS,
    /** Immediately after `@` in an inheritance clause, before an optional `!` and annotation name. */
    EXPECTING_INHERITANCE_ANNOTATION,
    /** Immediately after `@!` in an inheritance clause, waiting for the negated annotation name. */
    EXPECTING_INHERITANCE_ANNOTATION_NAME,
    /** After the inheritance supertype name, before an optional `{ ... }` member block or the next option. */
    AFTER_INHERITANCE_CLASS,
    /** Inside a `{ ... }` member specification block, where `@Annotation` filters may appear on members. */
    IN_MEMBER_BLOCK,
  }

  private enum class PendingArg {
    NONE,
    PATH_FILTER_OPTIONAL,
    PATH_FILTER_AFTER_COMMA,
    PATH_FILTER_ITEM,
    PATH_FILTER_MAYBE_COMMA,
    REQUIRED_SINGLE_UNQUOTED,
    OPTIONAL_SINGLE_UNQUOTED,
    INTEGER_ARG,
    OPTIMIZATION_ITEM,
    OPTIMIZATION_ITEM_BODY,
    OPTIMIZATION_IN_QUOTE,
    OPTIMIZATION_MAYBE_COMMA,
    PACKAGE_ARG,
    REQUIRED_BANNED_FILE,
    REQUIRED_BANNED_CLASSPATH,
    CLASSPATH_AFTER_ENTRY,
    CLASSPATH_IN_FILTER,
    OPTIONAL_BANNED_FILE_OR_STRING,
    BANNED_FILE_IN_QUOTE,
  }

  private class LineScannerState(
    var pendingArg: PendingArg = PendingArg.NONE,
    var pendingArgFromBanned: Boolean = false,
    var classpathSawFilterForEntry: Boolean = false,
    var classSpecState: ClassSpecState = ClassSpecState.NONE,
    var pendingIntLeadsToClassSpec: Boolean = false,
    var optimizationQuoteChar: Char = '\u0000',
    var bannedFileQuoteChar: Char = '\u0000',
    var bannedFileReturnToClasspath: Boolean = false,
  ) {
    fun copy(): LineScannerState =
      LineScannerState(
        pendingArg = pendingArg,
        pendingArgFromBanned = pendingArgFromBanned,
        classpathSawFilterForEntry = classpathSawFilterForEntry,
        classSpecState = classSpecState,
        pendingIntLeadsToClassSpec = pendingIntLeadsToClassSpec,
        optimizationQuoteChar = optimizationQuoteChar,
        bannedFileQuoteChar = bannedFileQuoteChar,
        bannedFileReturnToClasspath = bannedFileReturnToClasspath,
      )
  }

  private data class LineScanResult(
    val effectiveEnd: Int,
    val tokens: List<OptionToken>,
    val removedContinuationArgStart: Int = -1,
    val removedContinuationArgEnd: Int = -1,
    val resolvedPriorPackageValid: Boolean? = null,
    val pendingPackageTokenIndex: Int = -1,
    val closedPriorQuotedFile: Boolean = false,
  )

  private data class LineBannedAnalysis(
    val effectiveEnd: Int,
    val patterns: List<BannedLinePattern>,
    val removedContinuationArgStart: Int = -1,
    val removedContinuationArgEnd: Int = -1,
  )

  private data class BufferedLine(
    val rawLine: String,
    val scanResult: LineScanResult,
  )

  /**
   * R8 argument-taking options that `ProguardConfigurationParser.acceptString` matches by exact literal prefix without requiring a trailing
   * non-name delimiter (sorted longest-first). None of these is a prefix of another R8 option name.
   */
  private val PREFIX_MATCHED_ARG_OPTIONS =
    listOf(
      "floggerForInjectedClassNameObfuscation",
      "floggerInjectedLogSiteObfuscation",
      "inlinestaticmethodsthatloadclass",
      "maximumremovedandroidloglevel",
      "packageobfuscationdictionary",
      "classobfuscationdictionary",
      "forceremoveandroidloglevel",
      "adaptresourcefilecontents",
      "renamesourcefileattribute",
      "maximuminlinedcodelength",
      "keepresourcexmlelements",
      "processkotlinnullchecks",
      "flattenpackagehierarchy",
      "inlinesyntheticaccessor",
      "adaptresourcefilenames",
      "obfuscationdictionary",
      "optimizationpasses",
      "printconfiguration",
      "printblastradius",
      "repackageclasses",
      "keepdirectories",
      "laststageoutput",
      "basedirectory",
      "optimizations",
      "applymapping",
      "printmapping",
      "protomapping",
      "libraryjars",
      "printusage",
      "printseeds",
      "include",
      "outjars",
      "runtype",
      "ar_flag",
      "injars",
      "target",
      "dump",
    )

  private fun matchPrefixArgOption(line: String, nameStart: Int): String? {
    for (option in PREFIX_MATCHED_ARG_OPTIONS) {
      if (line.startsWith(option, startIndex = nameStart)) {
        return option
      }
    }
    return null
  }

  /** `-keep*` ProGuard/R8 options whose arguments start with a class specification; matched by exact option name. */
  private val KEEP_CLASS_SPEC_OPTIONS =
    setOf("keep", "keepclasseswithmembernames", "keepclasseswithmembers", "keepclassmembernames", "keepclassmembers", "keepnames")

  /**
   * Non-`-keep` ProGuard/R8 options whose arguments start with a class specification; R8 matches these via `acceptString(...)` without
   * requiring trailing whitespace (e.g. `-ifclass Foo { ... }`, `-if@Anno class Foo`).
   */
  private val PREFIX_CLASS_SPEC_OPTIONS =
    listOf(
        "alwaysclassinline",
        "alwaysinline",
        "assumemayhavesideeffects",
        "assumenoescapingparameters",
        "assumenoexternalreturnvalues",
        "assumenoexternalsideeffects",
        "assumenosideeffects",
        "assumevalues",
        "checkdiscard",
        "checkenumstringsdiscarded",
        "checkenumunboxed",
        "checkkotlinmetadatadiscarded",
        "convertchecknotnull",
        "dontinline",
        "identifiernamestring",
        "if",
        "isclassnamestring",
        "keepconstantarguments",
        "keepunusedarguments",
        "keepunusedreturnvalue",
        "neverclassinline",
        "neverinline",
        "neverreprocessclassinitializer",
        "neverreprocessmethod",
        "neversinglecallerinline",
        "reprocessclassinitializer",
        "reprocessmethod",
        "trace",
        "whyarenotsimple",
        "whyareyoukeeping",
        "whyareyounotinlining",
        "whyareyounotobfuscating",
      )
      .sortedByDescending { it.length }

  private fun matchPrefixClassSpecOption(line: String, nameStart: Int): String? {
    for (option in PREFIX_CLASS_SPEC_OPTIONS) {
      if (line.startsWith(option, startIndex = nameStart)) {
        return option
      }
    }
    return null
  }

  /** Class-type keywords matched by prefix in R8's `ProguardConfigurationParser.parseClassType()`. */
  private val CLASS_TYPE_PREFIX_KEYWORDS = listOf("class", "enum", "interface").sortedByDescending { it.length }

  /** Access flags and keep-rule modifiers matched by prefix before the class type in R8's parser. */
  private val CLASS_SPEC_HEADER_PREFIX_KEYWORDS =
    listOf(
        "abstract",
        "allowaccessmodification",
        "allowannotationremoval",
        "allowcodereplacement",
        "allowfinalmodification",
        "allowobfuscation",
        "allowoptimization",
        "allowpermittedsubclassesremoval",
        "allowrepackage",
        "allowshrinking",
        "disallowaccessmodification",
        "disallowcodereplacement",
        "disallowfinalmodification",
        "final",
        "includecode",
        "includedescriptorclasses",
        "public",
      )
      .sortedByDescending { it.length }

  /** Inheritance keywords matched by prefix in R8's `ProguardConfigurationParser.parseInheritance()`. */
  private val INHERITANCE_PREFIX_KEYWORDS = listOf("extends", "implements").sortedByDescending { it.length }

  private fun matchPrefixKeyword(line: String, start: Int, keywords: List<String>): String? {
    for (keyword in keywords) {
      if (line.startsWith(keyword, startIndex = start)) {
        return keyword
      }
    }
    return null
  }

  /** Matches R8's `StringUtils.isWhitespace()`, which includes UTF-8 BOM (`\uFEFF`). */
  private fun Char.isRuleWhitespace(): Boolean = isWhitespace() || this == '\uFEFF'

  private fun String.isRuleBlank(): Boolean = all { it.isRuleWhitespace() }

  private val CLASS_NAME_PATTERN_DELIMITERS = setOf('{', '}', ',', ';', '#', '@', '\'', '"', '!')
  private val CLASS_WORD_DELIMITERS = CLASS_NAME_PATTERN_DELIMITERS + setOf('*', '?', '-')

  private fun isDirectiveDelimiter(ch: Char): Boolean {
    return ch.isRuleWhitespace() || ch == '{' || ch == '}' || ch == ';' || ch == ',' || ch == '(' || ch == ')' || ch == '[' || ch == ']'
  }

  /**
   * Characters that terminate R8's `parseClassName()` after `@interface` (excluding `*`, `?`, and `-`, which are valid within annotation
   * class-name patterns like `@interface*`, `@interface?`, and `@interface-foo`).
   */
  private fun isAtInterfaceDelimiter(ch: Char): Boolean {
    return isDirectiveDelimiter(ch) || ch in CLASS_NAME_PATTERN_DELIMITERS
  }

  /** Consumes an annotation name token (quoted or unquoted) starting at [start] without advancing class-spec state. */
  private fun consumeAnnotationTokenEnd(line: String, start: Int): Int {
    if (start >= line.length || line[start] == '-') return start
    if (line[start] == '"' || line[start] == '\'') {
      val close = findMatchingQuote(line, start, allowBackslashEscape = false)
      return if (close != -1) close + 1 else start + 1
    }
    return readClassNamePatternEnd(line, start)
  }

  private fun isClassWordDelimiter(ch: Char): Boolean {
    return ch.isRuleWhitespace() || ch in CLASS_WORD_DELIMITERS
  }

  private fun readWordEnd(line: String, start: Int): Int {
    var i = start
    while (i < line.length && !isClassWordDelimiter(line[i])) {
      i++
    }
    return i
  }

  private fun readClassNamePatternEnd(line: String, start: Int): Int {
    var i = start
    while (i < line.length) {
      val ch = line[i]
      if (ch.isRuleWhitespace() || ch in CLASS_NAME_PATTERN_DELIMITERS || (ch == '-' && hasChainedBannedDirectiveAhead(line, i))) {
        break
      }
      i++
    }
    return i
  }

  private fun isOptionBoundary(ch: Char): Boolean {
    return isDirectiveDelimiter(ch) || ch == '"' || ch == '\''
  }

  private fun isPostOptionBoundary(ch: Char): Boolean {
    return !isOptionNameChar(ch) && ch != '-'
  }

  private fun isOptionNameChar(ch: Char): Boolean {
    return ch.isLetterOrDigit() || ch == '_'
  }

  private fun isOptimizationNameChar(ch: Char): Boolean {
    return Character.isAlphabetic(ch.code) || ch == '/' || ch == '*' || ch == '_'
  }

  private fun isPathFilterOption(optionName: String): Boolean {
    return optionName == "keepdirectories" || optionName == "adaptresourcefilenames" || optionName == "adaptresourcefilecontents"
  }

  private fun isRequiredSingleUnquotedArgOption(optionName: String): Boolean {
    return when (optionName) {
      "target",
      "protomapping",
      "maximuminlinedcodelength",
      "ar_flag",
      "floggerInjectedLogSiteObfuscation",
      "floggerForInjectedClassNameObfuscation",
      "inlinestaticmethodsthatloadclass",
      "inlinesyntheticaccessor",
      "keepresourcexmlelements",
      "outjars" -> true
      else -> false
    }
  }

  private fun isOptionalSingleUnquotedArgOption(optionName: String): Boolean {
    return when (optionName) {
      "runtype",
      "laststageoutput",
      "dump" -> true
      else -> false
    }
  }

  private fun isIntegerArgOption(optionName: String): Boolean {
    return optionName == "optimizationpasses" || isIntThenClassSpecOption(optionName)
  }

  private fun isIntThenClassSpecOption(optionName: String): Boolean {
    return optionName == "maximumremovedandroidloglevel" || optionName == "forceremoveandroidloglevel"
  }

  private fun isOptimizationListOption(optionName: String): Boolean {
    return optionName == "optimizations"
  }

  private fun isBannedRequiredFileOption(optionName: String): Boolean {
    return when (optionName) {
      "include",
      "basedirectory",
      "injars",
      "libraryjars",
      "applymapping",
      "obfuscationdictionary",
      "classobfuscationdictionary",
      "packageobfuscationdictionary",
      "printblastradius" -> true
      else -> false
    }
  }

  private fun isBannedOptionalFileOrStringOption(optionName: String): Boolean {
    return when (optionName) {
      "printconfiguration",
      "printmapping",
      "printseeds",
      "printusage",
      "renamesourcefileattribute",
      "processkotlinnullchecks" -> true
      else -> false
    }
  }

  private fun findMatchingQuote(line: String, startIndex: Int, allowBackslashEscape: Boolean = true): Int {
    val quote = line[startIndex]
    var i = startIndex + 1
    while (i < line.length) {
      val ch = line[i]
      if (allowBackslashEscape && ch == '\\' && i + 1 < line.length) {
        i += 2
        continue
      }
      if (ch == quote) return i
      i++
    }
    return -1
  }

  private fun consumeSingleUnquotedArgument(line: String, argStart: Int): Int {
    var i = argStart
    while (i < line.length && !line[i].isRuleWhitespace()) {
      if (line[i] == '-' && i > argStart && (line[i - 1] == '"' || line[i - 1] == '\'') && hasChainedBannedDirectiveAhead(line, i)) {
        break
      }
      i++
    }
    return i
  }

  private fun startsMultiLineQuotedFileToken(line: String, argStart: Int): Boolean {
    if (argStart >= line.length) return false
    val ch = line[argStart]
    return (ch == '"' || ch == '\'') && findMatchingQuote(line, argStart, allowBackslashEscape = false) == -1
  }

  /**
   * Consumes a single file/string token belonging to a banned file/classpath/string directive so `-`-prefixed filenames (`-foo.jar`) and
   * mid-token `#` are not mis-tokenized as separate directives or comments.
   */
  private fun consumeSingleFileToken(line: String, argStart: Int, stopAtPathSeparator: Boolean): Int {
    var i = argStart
    if (i >= line.length) return i
    val ch = line[i]
    if (ch == '"' || ch == '\'') {
      val close = findMatchingQuote(line, i, allowBackslashEscape = false)
      if (close != -1) {
        return close + 1
      }
      while (i < line.length && !line[i].isRuleWhitespace() && line[i] != '{' && line[i] != '}') {
        i++
      }
      return i
    }
    while (i < line.length && !line[i].isRuleWhitespace()) {
      if (stopAtPathSeparator && (line[i] == ':' || line[i] == ';' || line[i] == '(')) {
        break
      }
      i++
    }
    return i
  }

  /**
   * Returns true if [dashIndex] starts a hyphen-chained sequence of `-option` tokens where at least one option in the chain is a banned
   * global option (or requires a package argument) ending at a valid directive boundary. Detects chains like `-dontoptimize-include`,
   * `-dontwarn-verbose-dontoptimize`, and `-convert_proto_enum_to_string-dontoptimize`.
   */
  private fun hasChainedBannedDirectiveAhead(line: String, dashIndex: Int): Boolean {
    var pos = dashIndex
    while (pos < line.length && line[pos] == '-') {
      val prefixMatch = matchPrefixArgOption(line, pos + 1)
      val name: String
      val end: Int
      if (prefixMatch != null) {
        name = prefixMatch
        end = pos + 1 + prefixMatch.length
      } else {
        var scanEnd = pos + 1
        while (scanEnd < line.length && isOptionNameChar(line[scanEnd])) {
          scanEnd++
        }
        if (scanEnd == pos + 1) return false
        name = line.substring(pos + 1, scanEnd)
        end = scanEnd
        val atValidEnd =
          end == line.length ||
            isPostOptionBoundary(line[end]) ||
            (line[end] == '-' && end + 1 < line.length && isOptionNameChar(line[end + 1]))
        if (!atValidEnd) return false
      }
      if (isBannedOption(name) || isBannedOptionWithoutPackageArg(name)) {
        return true
      }
      if (end == line.length || line[end] != '-') return false
      pos = end
    }
    return false
  }

  /**
   * Scans `-option` directives and `@filename` include shorthand before any unquoted `#` line comment, carrying pending multi-line argument
   * and class-specification state in [state].
   * - Matches R8's `ProguardConfigurationParser.acceptString` exact-prefix behavior for argument-taking options (catching concatenated
   *   arguments like `-includeevil.pro`, `-dumpout.txt`, `-printmappingmap.txt`, `-processkotlinnullchecksremove`).
   * - Tracks class-specification headers and `{ ... }` member blocks so top-level `@filename` includes are banned while legitimate
   *   `@Annotation` filters and `@interface` class types remain allowed.
   * - Respects matched closed quoted literals (with backslash escapes in Java expression contexts) except inside R8 unquoted argument
   *   contexts (path-filter options and required/optional single-arg options).
   * - Treats any unquoted `#` in the main loop as a line comment, restricting mid-token `#` consumption to R8 argument consumers where `#`
   *   is part of token text (path filters, unquoted single-arg options, and banned file/string arguments).
   * - Tracks multi-line argument state across newlines for path filters, unquoted single-arg options, integer options
   *   (`-optimizationpasses`, `-maximumremovedandroidloglevel`, `-forceremoveandroidloglevel`), `-optimizations`, package-scoped options
   *   (`-repackageclasses`, `-flattenpackagehierarchy`), and banned file/classpath/string options.
   */
  private fun scanLineDirectives(line: String, state: LineScannerState, allowMultiLineQuotedFile: Boolean = true): LineScanResult {
    val tokens = mutableListOf<OptionToken>()
    var effectiveEnd = line.length
    var prevTokenEnd = -1
    var removedContinuationArgStart = -1
    var removedContinuationArgEnd = -1
    var resolvedPriorPackageValid: Boolean? = null
    var currentLinePendingPackageTokenIndex = -1
    var closedPriorQuotedFile = false
    var activeBannedTokenIndex = -1
    fun extendRemovedContinuationArg(start: Int, end: Int) {
      if (end <= start) return
      if (removedContinuationArgStart < 0) {
        removedContinuationArgStart = start
      }
      removedContinuationArgEnd = end
    }
    fun recordBannedArgSpan(start: Int, end: Int) {
      if (end <= start) return
      if (activeBannedTokenIndex >= 0) {
        val token = tokens[activeBannedTokenIndex]
        if (end > token.directiveEndIndex) {
          token.directiveEndIndex = end
        }
      } else if (state.pendingArgFromBanned && tokens.isEmpty()) {
        extendRemovedContinuationArg(start, end)
      }
    }
    var i = 0
    while (i < line.length) {
      val ch = line[i]
      if (state.pendingArg == PendingArg.BANNED_FILE_IN_QUOTE) {
        val close = line.indexOf(state.bannedFileQuoteChar, startIndex = i)
        if (close != -1) {
          val argEnd = close + 1
          recordBannedArgSpan(i, argEnd)
          prevTokenEnd = argEnd
          i = argEnd
          closedPriorQuotedFile = true
          state.bannedFileQuoteChar = '\u0000'
          if (state.bannedFileReturnToClasspath) {
            state.bannedFileReturnToClasspath = false
            state.classpathSawFilterForEntry = false
            state.pendingArg = PendingArg.CLASSPATH_AFTER_ENTRY
          } else {
            state.pendingArg = PendingArg.NONE
            state.pendingArgFromBanned = false
            activeBannedTokenIndex = -1
          }
        } else {
          recordBannedArgSpan(i, line.length)
          i = line.length
        }
        continue
      }
      if (state.pendingArg != PendingArg.NONE) {
        if (ch.isRuleWhitespace()) {
          i++
          continue
        }
        if (ch == '#') {
          effectiveEnd = i
          break
        }
        when (state.pendingArg) {
          PendingArg.PATH_FILTER_OPTIONAL -> {
            // R8's parseOptionalPathFilter() checks isOptionalArgumentGiven() (!hasNextChar('-') && !hasNextChar('@')).
            if (ch == '-' || ch == '@' || ch == ',') {
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              continue
            }
            if (ch == '!') {
              i++
              state.pendingArg = PendingArg.PATH_FILTER_ITEM
              continue
            }
            while (i < line.length && !line[i].isRuleWhitespace() && line[i] != ',') {
              i++
            }
            state.pendingArg = PendingArg.PATH_FILTER_MAYBE_COMMA
          }
          PendingArg.PATH_FILTER_AFTER_COMMA -> {
            if (ch == ',') {
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              continue
            }
            if (ch == '!') {
              i++
              state.pendingArg = PendingArg.PATH_FILTER_ITEM
              continue
            }
            while (i < line.length && !line[i].isRuleWhitespace() && line[i] != ',') {
              i++
            }
            state.pendingArg = PendingArg.PATH_FILTER_MAYBE_COMMA
          }
          PendingArg.PATH_FILTER_ITEM -> {
            if (ch == ',') {
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              continue
            }
            while (i < line.length && !line[i].isRuleWhitespace() && line[i] != ',') {
              i++
            }
            state.pendingArg = PendingArg.PATH_FILTER_MAYBE_COMMA
          }
          PendingArg.PATH_FILTER_MAYBE_COMMA -> {
            if (ch == ',') {
              i++
              state.pendingArg = PendingArg.PATH_FILTER_AFTER_COMMA
            } else {
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
            }
          }
          PendingArg.REQUIRED_SINGLE_UNQUOTED -> {
            val argStart = i
            val argEnd = consumeSingleUnquotedArgument(line, argStart)
            recordBannedArgSpan(argStart, argEnd)
            if (argEnd > argStart) {
              prevTokenEnd = argEnd
            }
            i = argEnd
            state.pendingArg = PendingArg.NONE
            state.pendingArgFromBanned = false
            activeBannedTokenIndex = -1
          }
          PendingArg.OPTIONAL_SINGLE_UNQUOTED -> {
            if (ch == '-' || ch == '@') {
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              activeBannedTokenIndex = -1
              continue
            }
            val argStart = i
            val argEnd = consumeSingleUnquotedArgument(line, argStart)
            recordBannedArgSpan(argStart, argEnd)
            if (argEnd > argStart) {
              prevTokenEnd = argEnd
            }
            i = argEnd
            state.pendingArg = PendingArg.NONE
            state.pendingArgFromBanned = false
            activeBannedTokenIndex = -1
          }
          PendingArg.INTEGER_ARG -> {
            val argStart = i
            if (ch == '-' && i + 1 < line.length && line[i + 1].isDigit()) {
              i += 2
              while (i < line.length && line[i].isDigit()) {
                i++
              }
              prevTokenEnd = i
            } else if (ch.isDigit()) {
              i++
              while (i < line.length && line[i].isDigit()) {
                i++
              }
              prevTokenEnd = i
            }
            state.pendingArg = PendingArg.NONE
            state.pendingArgFromBanned = false
            if (state.pendingIntLeadsToClassSpec) {
              state.pendingIntLeadsToClassSpec = false
              if (state.classSpecState != ClassSpecState.IN_MEMBER_BLOCK) {
                state.classSpecState = ClassSpecState.EXPECTING_CLASS_TYPE
              }
            }
            if (i == argStart) {
              continue
            }
          }
          PendingArg.OPTIMIZATION_ITEM -> {
            if (ch == '"' || ch == '\'') {
              val close = findMatchingQuote(line, i, allowBackslashEscape = false)
              if (close != -1) {
                i = close + 1
                prevTokenEnd = i
                state.pendingArg = PendingArg.OPTIMIZATION_MAYBE_COMMA
              } else {
                state.optimizationQuoteChar = ch
                state.pendingArg = PendingArg.OPTIMIZATION_IN_QUOTE
                i++
              }
            } else if (ch == '!') {
              i++
              prevTokenEnd = i
              state.pendingArg = PendingArg.OPTIMIZATION_ITEM_BODY
            } else if (ch == ',') {
              i++
              prevTokenEnd = i
            } else {
              val argStart = i
              while (i < line.length && isOptimizationNameChar(line[i])) {
                i++
              }
              if (i > argStart) {
                prevTokenEnd = i
                state.pendingArg = PendingArg.OPTIMIZATION_MAYBE_COMMA
              } else {
                state.pendingArg = PendingArg.NONE
              }
            }
          }
          PendingArg.OPTIMIZATION_ITEM_BODY -> {
            val argStart = i
            while (i < line.length && isOptimizationNameChar(line[i])) {
              i++
            }
            if (i > argStart) {
              prevTokenEnd = i
              state.pendingArg = PendingArg.OPTIMIZATION_MAYBE_COMMA
            } else if (ch == ',') {
              i++
              prevTokenEnd = i
              state.pendingArg = PendingArg.OPTIMIZATION_ITEM
            } else if (ch == '"' || ch == '\'') {
              val close = findMatchingQuote(line, i, allowBackslashEscape = false)
              if (close != -1) {
                i = close + 1
                prevTokenEnd = i
                state.pendingArg = PendingArg.OPTIMIZATION_MAYBE_COMMA
              } else {
                state.optimizationQuoteChar = ch
                state.pendingArg = PendingArg.OPTIMIZATION_IN_QUOTE
                i++
              }
            } else {
              state.pendingArg = PendingArg.NONE
            }
          }
          PendingArg.OPTIMIZATION_IN_QUOTE -> {
            if (ch == state.optimizationQuoteChar) {
              i++
              prevTokenEnd = i
              state.optimizationQuoteChar = '\u0000'
              state.pendingArg = PendingArg.OPTIMIZATION_MAYBE_COMMA
            } else if (ch == '-' || ch == '@') {
              state.optimizationQuoteChar = '\u0000'
              state.pendingArg = PendingArg.NONE
              continue
            } else {
              i++
            }
          }
          PendingArg.OPTIMIZATION_MAYBE_COMMA -> {
            if (ch == ',') {
              i++
              state.pendingArg = PendingArg.OPTIMIZATION_ITEM
            } else {
              state.pendingArg = PendingArg.NONE
            }
          }
          PendingArg.PACKAGE_ARG -> {
            val fromPriorLine = currentLinePendingPackageTokenIndex < 0
            val isValid: Boolean
            if (ch == '"' || ch == '\'') {
              val argStart = i
              val close = findMatchingQuote(line, i, allowBackslashEscape = false)
              if (close != -1 && line.substring(i + 1, close).isRuleBlank()) {
                val argEnd = close + 1
                isValid = false
                if (fromPriorLine) {
                  extendRemovedContinuationArg(argStart, argEnd)
                } else {
                  tokens[currentLinePendingPackageTokenIndex].directiveEndIndex = argEnd
                }
                prevTokenEnd = argEnd
                i = argEnd
              } else {
                // R8's parsePackageNameOrEmptyString() never allows whitespace inside a package name, and cross-file
                // PackageObfuscationMode.REPACKAGE causes -flattenpackagehierarchy to call skipSingleArgument() (stopping at whitespace).
                // Only accept a closing quote before the first whitespace or brace so cross-token quotes cannot hide directives.
                var j = i + 1
                var foundClose = -1
                while (j < line.length && !line[j].isRuleWhitespace() && line[j] != '{' && line[j] != '}') {
                  if (line[j] == ch) {
                    foundClose = j
                    break
                  }
                  j++
                }
                val argEnd = if (foundClose != -1) foundClose + 1 else j
                val value = if (foundClose != -1) line.substring(i + 1, foundClose) else ""
                isValid = foundClose != -1 && value.isNotEmpty() && !value.startsWith('@')
                if (!isValid) {
                  if (fromPriorLine) {
                    extendRemovedContinuationArg(argStart, argEnd)
                  } else {
                    tokens[currentLinePendingPackageTokenIndex].directiveEndIndex = argEnd
                  }
                }
                prevTokenEnd = argEnd
                i = argEnd
              }
            } else if (isDirectiveDelimiter(ch) || ch == '-' || ch == '@') {
              isValid = false
            } else {
              val argStart = i
              while (i < line.length && !isOptionBoundary(line[i]) && line[i] != '-' && line[i] != '#' && line[i] != '@') {
                i++
              }
              val value = line.substring(argStart, i)
              isValid = value.isNotEmpty() && !value.startsWith('@') && !value.startsWith('-')
              if (i > argStart) {
                prevTokenEnd = i
              }
            }

            if (fromPriorLine) {
              resolvedPriorPackageValid = isValid
            } else {
              tokens[currentLinePendingPackageTokenIndex].hasValidPackageArg = isValid
              currentLinePendingPackageTokenIndex = -1
            }
            if (isValid && state.classSpecState != ClassSpecState.IN_MEMBER_BLOCK) {
              state.classSpecState = ClassSpecState.NONE
            }
            state.pendingArg = PendingArg.NONE
            state.pendingArgFromBanned = false
          }
          PendingArg.REQUIRED_BANNED_FILE -> {
            val argStart = i
            if (allowMultiLineQuotedFile && startsMultiLineQuotedFileToken(line, argStart)) {
              recordBannedArgSpan(argStart, line.length)
              prevTokenEnd = line.length
              i = line.length
              state.bannedFileQuoteChar = ch
              state.bannedFileReturnToClasspath = false
              state.pendingArg = PendingArg.BANNED_FILE_IN_QUOTE
            } else {
              val argEnd = consumeSingleFileToken(line, argStart, stopAtPathSeparator = false)
              recordBannedArgSpan(argStart, argEnd)
              if (argEnd > argStart) {
                prevTokenEnd = argEnd
              }
              i = argEnd
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              activeBannedTokenIndex = -1
            }
          }
          PendingArg.REQUIRED_BANNED_CLASSPATH -> {
            val argStart = i
            if (allowMultiLineQuotedFile && startsMultiLineQuotedFileToken(line, argStart)) {
              recordBannedArgSpan(argStart, line.length)
              prevTokenEnd = line.length
              i = line.length
              state.bannedFileQuoteChar = ch
              state.bannedFileReturnToClasspath = true
              state.pendingArg = PendingArg.BANNED_FILE_IN_QUOTE
            } else {
              val argEnd = consumeSingleFileToken(line, argStart, stopAtPathSeparator = true)
              recordBannedArgSpan(argStart, argEnd)
              if (argEnd > argStart) {
                prevTokenEnd = argEnd
                i = argEnd
                state.classpathSawFilterForEntry = false
                state.pendingArg = PendingArg.CLASSPATH_AFTER_ENTRY
              } else if (ch == '(' || ch == ':' || ch == ';') {
                state.classpathSawFilterForEntry = false
                state.pendingArg = PendingArg.CLASSPATH_AFTER_ENTRY
              } else {
                state.pendingArg = PendingArg.NONE
                state.pendingArgFromBanned = false
                state.classpathSawFilterForEntry = false
                activeBannedTokenIndex = -1
              }
            }
          }
          PendingArg.CLASSPATH_AFTER_ENTRY -> {
            if (!state.classpathSawFilterForEntry && ch == '(') {
              recordBannedArgSpan(i, i + 1)
              i++
              prevTokenEnd = i
              state.classpathSawFilterForEntry = true
              state.pendingArg = PendingArg.CLASSPATH_IN_FILTER
            } else if (ch == ':' || ch == ';') {
              recordBannedArgSpan(i, i + 1)
              i++
              prevTokenEnd = i
              state.classpathSawFilterForEntry = false
              state.pendingArg = PendingArg.REQUIRED_BANNED_CLASSPATH
            } else {
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              state.classpathSawFilterForEntry = false
              activeBannedTokenIndex = -1
            }
          }
          PendingArg.CLASSPATH_IN_FILTER -> {
            // R8's parseClassPathFilters()/parseFileFilter() has no quote delimiters or nested '(' balancing and exits on the first ')'.
            val segStart = i
            var hitComment = false
            while (i < line.length) {
              val c = line[i]
              if (c == '#' && (i == 0 || line[i - 1].isRuleWhitespace() || line[i - 1] == '(' || line[i - 1] == ',')) {
                effectiveEnd = i
                hitComment = true
                break
              } else if (c == ')') {
                i++
                prevTokenEnd = i
                state.pendingArg = PendingArg.CLASSPATH_AFTER_ENTRY
                break
              } else {
                i++
              }
            }
            var segEnd = i
            while (segEnd > segStart && line[segEnd - 1].isRuleWhitespace()) {
              segEnd--
            }
            recordBannedArgSpan(segStart, segEnd)
            if (hitComment) {
              break
            }
          }
          PendingArg.OPTIONAL_BANNED_FILE_OR_STRING -> {
            if (ch == '-' || ch == '@') {
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              activeBannedTokenIndex = -1
              continue
            }
            val argStart = i
            if (allowMultiLineQuotedFile && startsMultiLineQuotedFileToken(line, argStart)) {
              recordBannedArgSpan(argStart, line.length)
              prevTokenEnd = line.length
              i = line.length
              state.bannedFileQuoteChar = ch
              state.bannedFileReturnToClasspath = false
              state.pendingArg = PendingArg.BANNED_FILE_IN_QUOTE
            } else {
              val argEnd = consumeSingleFileToken(line, argStart, stopAtPathSeparator = false)
              recordBannedArgSpan(argStart, argEnd)
              if (argEnd > argStart) {
                prevTokenEnd = argEnd
              }
              i = argEnd
              state.pendingArg = PendingArg.NONE
              state.pendingArgFromBanned = false
              activeBannedTokenIndex = -1
            }
          }
          PendingArg.BANNED_FILE_IN_QUOTE -> Unit
          PendingArg.NONE -> Unit
        }
        continue
      }

      if (ch.isRuleWhitespace()) {
        i++
        continue
      }
      if (ch == '#') {
        effectiveEnd = i
        break
      }

      when (state.classSpecState) {
        ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION -> {
          val interfaceKeyword = "interface"
          val afterInterface = i + interfaceKeyword.length
          if (
            line.startsWith(interfaceKeyword, startIndex = i) &&
              (afterInterface == line.length || isAtInterfaceDelimiter(line[afterInterface]))
          ) {
            state.classSpecState = ClassSpecState.EXPECTING_CLASS_NAME
            prevTokenEnd = afterInterface
            i = afterInterface
            continue
          }
          if (ch == '!') {
            state.classSpecState = ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION_NAME
            i++
            continue
          }
          val end = consumeAnnotationTokenEnd(line, i)
          state.classSpecState = ClassSpecState.EXPECTING_CLASS_TYPE
          if (end > i) {
            prevTokenEnd = end
            i = end
            continue
          }
        }
        ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION_NAME -> {
          val end = consumeAnnotationTokenEnd(line, i)
          state.classSpecState = ClassSpecState.EXPECTING_CLASS_TYPE
          if (end > i) {
            prevTokenEnd = end
            i = end
            continue
          }
        }
        ClassSpecState.EXPECTING_NEGATED_AT_INTERFACE -> {
          val interfaceKeyword = "interface"
          if (line.startsWith(interfaceKeyword, startIndex = i)) {
            val afterInterface = i + interfaceKeyword.length
            state.classSpecState = ClassSpecState.EXPECTING_CLASS_NAME
            prevTokenEnd = afterInterface
            i = afterInterface
            continue
          }
          val end = consumeAnnotationTokenEnd(line, i)
          state.classSpecState = ClassSpecState.EXPECTING_CLASS_TYPE
          if (end > i) {
            prevTokenEnd = end
            i = end
            continue
          }
        }
        ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION -> {
          if (ch == '!') {
            state.classSpecState = ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION_NAME
            i++
            continue
          }
          val end = consumeAnnotationTokenEnd(line, i)
          state.classSpecState = ClassSpecState.EXPECTING_INHERITANCE_CLASS
          if (end > i) {
            prevTokenEnd = end
            i = end
            continue
          }
        }
        ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION_NAME -> {
          val end = consumeAnnotationTokenEnd(line, i)
          state.classSpecState = ClassSpecState.EXPECTING_INHERITANCE_CLASS
          if (end > i) {
            prevTokenEnd = end
            i = end
            continue
          }
        }
        else -> Unit
      }

      when (ch) {
        '\'',
        '"' -> {
          val allowEscapes =
            state.classSpecState != ClassSpecState.EXPECTING_CLASS_NAME &&
              state.classSpecState != ClassSpecState.EXPECTING_INHERITANCE_CLASS
          val close = findMatchingQuote(line, i, allowBackslashEscape = allowEscapes)
          val nextIndex = if (close != -1) close + 1 else i + 1
          if (close != -1) {
            if (state.classSpecState == ClassSpecState.EXPECTING_CLASS_NAME) {
              state.classSpecState = ClassSpecState.AFTER_CLASS_NAME
              prevTokenEnd = nextIndex
            } else if (state.classSpecState == ClassSpecState.EXPECTING_INHERITANCE_CLASS) {
              state.classSpecState = ClassSpecState.AFTER_INHERITANCE_CLASS
              prevTokenEnd = nextIndex
            }
          }
          i = nextIndex
        }
        '{' -> {
          if (state.classSpecState == ClassSpecState.AFTER_CLASS_NAME || state.classSpecState == ClassSpecState.AFTER_INHERITANCE_CLASS) {
            state.classSpecState = ClassSpecState.IN_MEMBER_BLOCK
          }
          i++
        }
        '}' -> {
          if (state.classSpecState == ClassSpecState.IN_MEMBER_BLOCK) {
            state.classSpecState = ClassSpecState.NONE
          }
          i++
        }
        '@' -> {
          when (state.classSpecState) {
            ClassSpecState.IN_MEMBER_BLOCK -> i++
            ClassSpecState.EXPECTING_CLASS_TYPE -> {
              state.classSpecState = ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION
              i++
            }
            ClassSpecState.EXPECTING_INHERITANCE_CLASS -> {
              state.classSpecState = ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION
              i++
            }
            ClassSpecState.NONE,
            ClassSpecState.EXPECTING_CLASS_NAME,
            ClassSpecState.AFTER_CLASS_NAME,
            ClassSpecState.AFTER_INHERITANCE_CLASS,
            ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION,
            ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION_NAME,
            ClassSpecState.EXPECTING_NEGATED_AT_INTERFACE,
            ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION,
            ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION_NAME -> {
              val tokenIdx = tokens.size
              tokens.add(
                OptionToken(
                  name = "include",
                  startIndex = i,
                  endIndex = i + 1,
                  displayOption = "@ (shorthand for -include)",
                )
              )
              prevTokenEnd = i + 1
              i++
              state.pendingArg = PendingArg.REQUIRED_BANNED_FILE
              state.pendingArgFromBanned = true
              activeBannedTokenIndex = tokenIdx
            }
          }
        }
        '-' -> {
          if (i == 0 || prevTokenEnd == i || isOptionBoundary(line[i - 1])) {
            val prefixMatch = matchPrefixArgOption(line, i + 1)
            val classSpecPrefixMatch = if (prefixMatch == null) matchPrefixClassSpecOption(line, i + 1) else null
            val name: String
            val end: Int
            val validEnd: Boolean
            if (prefixMatch != null) {
              name = prefixMatch
              end = i + 1 + prefixMatch.length
              validEnd = true
            } else if (classSpecPrefixMatch != null) {
              name = classSpecPrefixMatch
              end = i + 1 + classSpecPrefixMatch.length
              validEnd = true
            } else {
              var scanEnd = i + 1
              while (scanEnd < line.length && isOptionNameChar(line[scanEnd])) {
                scanEnd++
              }
              name = if (scanEnd > i + 1) line.substring(i + 1, scanEnd) else ""
              end = scanEnd
              val isChainedNextOption = end < line.length && line[end] == '-' && end + 1 < line.length && isOptionNameChar(line[end + 1])
              validEnd = end > i + 1 && (end == line.length || isPostOptionBoundary(line[end]) || isChainedNextOption)
            }
            if (validEnd) {
              val tokenIdx = tokens.size
              tokens.add(OptionToken(name = name, startIndex = i, endIndex = end))
              prevTokenEnd = end
              i = end
              val isBanned = isBannedOption(name)
              val isMissingPkgOption = isBannedOptionWithoutPackageArg(name)
              if (isPathFilterOption(name)) {
                state.pendingArg = PendingArg.PATH_FILTER_OPTIONAL
                state.pendingArgFromBanned = false
                activeBannedTokenIndex = -1
              } else if (isRequiredSingleUnquotedArgOption(name)) {
                state.pendingArg = PendingArg.REQUIRED_SINGLE_UNQUOTED
                state.pendingArgFromBanned = isBanned
                activeBannedTokenIndex = if (isBanned) tokenIdx else -1
              } else if (isOptionalSingleUnquotedArgOption(name)) {
                state.pendingArg = PendingArg.OPTIONAL_SINGLE_UNQUOTED
                state.pendingArgFromBanned = isBanned
                activeBannedTokenIndex = if (isBanned) tokenIdx else -1
              } else if (isIntegerArgOption(name)) {
                state.pendingArg = PendingArg.INTEGER_ARG
                state.pendingArgFromBanned = false
                state.pendingIntLeadsToClassSpec = isIntThenClassSpecOption(name)
                activeBannedTokenIndex = -1
              } else if (isOptimizationListOption(name)) {
                state.pendingArg = PendingArg.OPTIMIZATION_ITEM
                state.pendingArgFromBanned = false
                activeBannedTokenIndex = -1
              } else if (isMissingPkgOption) {
                state.pendingArg = PendingArg.PACKAGE_ARG
                state.pendingArgFromBanned = false
                activeBannedTokenIndex = -1
                currentLinePendingPackageTokenIndex = tokenIdx
              } else if (isBannedRequiredFileOption(name)) {
                state.pendingArg =
                  if (name == "injars" || name == "libraryjars") {
                    state.classpathSawFilterForEntry = false
                    PendingArg.REQUIRED_BANNED_CLASSPATH
                  } else {
                    PendingArg.REQUIRED_BANNED_FILE
                  }
                state.pendingArgFromBanned = true
                activeBannedTokenIndex = tokenIdx
              } else if (isBannedOptionalFileOrStringOption(name)) {
                state.pendingArg = PendingArg.OPTIONAL_BANNED_FILE_OR_STRING
                state.pendingArgFromBanned = true
                activeBannedTokenIndex = tokenIdx
              }
              if (!isBanned && !isMissingPkgOption && state.classSpecState != ClassSpecState.IN_MEMBER_BLOCK) {
                state.classSpecState =
                  if (classSpecPrefixMatch != null || name in KEEP_CLASS_SPEC_OPTIONS) {
                    ClassSpecState.EXPECTING_CLASS_TYPE
                  } else {
                    ClassSpecState.NONE
                  }
              }
              continue
            }
          }
          i++
        }
        else -> {
          when (state.classSpecState) {
            ClassSpecState.EXPECTING_CLASS_TYPE -> {
              if (ch == '!') {
                if (i + 1 < line.length && line[i + 1] == '@') {
                  state.classSpecState = ClassSpecState.EXPECTING_NEGATED_AT_INTERFACE
                  i += 2
                } else {
                  i++
                }
              } else if (ch == ',' || ch == ';') {
                i++
              } else {
                val classTypeMatch = matchPrefixKeyword(line, i, CLASS_TYPE_PREFIX_KEYWORDS)
                if (classTypeMatch != null) {
                  state.classSpecState = ClassSpecState.EXPECTING_CLASS_NAME
                  val end = i + classTypeMatch.length
                  prevTokenEnd = end
                  i = end
                } else {
                  val headerPrefixMatch = matchPrefixKeyword(line, i, CLASS_SPEC_HEADER_PREFIX_KEYWORDS)
                  if (headerPrefixMatch != null) {
                    val end = i + headerPrefixMatch.length
                    prevTokenEnd = end
                    i = end
                  } else {
                    val wordEnd = readWordEnd(line, i)
                    if (wordEnd > i) {
                      prevTokenEnd = wordEnd
                      i = wordEnd
                    } else {
                      i++
                    }
                  }
                }
              }
            }
            ClassSpecState.EXPECTING_CLASS_NAME -> {
              if (ch == '!') {
                i++
              } else {
                val end = readClassNamePatternEnd(line, i)
                if (end > i) {
                  state.classSpecState = ClassSpecState.AFTER_CLASS_NAME
                  prevTokenEnd = end
                  i = end
                } else {
                  i++
                }
              }
            }
            ClassSpecState.AFTER_CLASS_NAME -> {
              if (ch == ',') {
                state.classSpecState = ClassSpecState.EXPECTING_CLASS_NAME
                i++
              } else {
                val inheritanceMatch = matchPrefixKeyword(line, i, INHERITANCE_PREFIX_KEYWORDS)
                if (inheritanceMatch != null) {
                  state.classSpecState = ClassSpecState.EXPECTING_INHERITANCE_CLASS
                  val end = i + inheritanceMatch.length
                  prevTokenEnd = end
                  i = end
                } else {
                  val wordEnd = readWordEnd(line, i)
                  if (wordEnd > i) {
                    prevTokenEnd = wordEnd
                    i = wordEnd
                  } else {
                    i++
                  }
                }
              }
            }
            ClassSpecState.EXPECTING_INHERITANCE_CLASS -> {
              if (ch == '!') {
                i++
              } else {
                val end = readClassNamePatternEnd(line, i)
                if (end > i) {
                  state.classSpecState = ClassSpecState.AFTER_INHERITANCE_CLASS
                  prevTokenEnd = end
                  i = end
                } else {
                  i++
                }
              }
            }
            ClassSpecState.NONE,
            ClassSpecState.AFTER_INHERITANCE_CLASS,
            ClassSpecState.IN_MEMBER_BLOCK,
            ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION,
            ClassSpecState.EXPECTING_CLASS_TYPE_ANNOTATION_NAME,
            ClassSpecState.EXPECTING_NEGATED_AT_INTERFACE,
            ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION,
            ClassSpecState.EXPECTING_INHERITANCE_ANNOTATION_NAME -> i++
          }
        }
      }
    }
    return LineScanResult(
      effectiveEnd = effectiveEnd,
      tokens = tokens,
      removedContinuationArgStart = removedContinuationArgStart,
      removedContinuationArgEnd = removedContinuationArgEnd,
      resolvedPriorPackageValid = resolvedPriorPackageValid,
      pendingPackageTokenIndex = currentLinePendingPackageTokenIndex,
      closedPriorQuotedFile = closedPriorQuotedFile,
    )
  }

  private fun buildLineBannedAnalysis(keepLine: String, scanResult: LineScanResult): LineBannedAnalysis {
    val effectiveEnd = scanResult.effectiveEnd
    val tokens = scanResult.tokens
    val banned = mutableListOf<BannedLinePattern>()
    for (index in tokens.indices) {
      val token = tokens[index]
      val nextStart = if (index + 1 < tokens.size) tokens[index + 1].startIndex else effectiveEnd
      val isBannedGlobal = isBannedOption(token.name)
      val isMissingPackage = !isBannedGlobal && isBannedOptionWithoutPackageArg(token.name) && token.hasValidPackageArg != true
      if (isBannedGlobal || isMissingPackage) {
        var directiveEnd = minOf(token.directiveEndIndex, nextStart)
        if (directiveEnd < nextStart && keepLine[directiveEnd] == ';') {
          directiveEnd++
        }
        banned.add(
          BannedLinePattern(
            option = token.name,
            requiresArgumentInConsumerRules = isMissingPackage,
            startIndex = token.startIndex,
            endIndex = directiveEnd,
            displayOption = token.displayOption,
          )
        )
      }
    }
    if (banned.isNotEmpty() && effectiveEnd < keepLine.length) {
      val last = banned.last()
      if (keepLine.substring(last.endIndex, effectiveEnd).isRuleBlank()) {
        banned[banned.lastIndex] =
          BannedLinePattern(
            requiresArgumentInConsumerRules = last.requiresArgumentInConsumerRules,
            option = last.option,
            startIndex = last.startIndex,
            endIndex = keepLine.length,
            displayOption = last.displayOption,
          )
      }
    }
    return LineBannedAnalysis(
      effectiveEnd = effectiveEnd,
      patterns = banned,
      removedContinuationArgStart = scanResult.removedContinuationArgStart,
      removedContinuationArgEnd = scanResult.removedContinuationArgEnd,
    )
  }

  private fun forEachAnalyzedLine(lines: Sequence<String>, onLine: (String, LineBannedAnalysis) -> Unit) {
    val state = LineScannerState()
    val pendingPackageLines = mutableListOf<BufferedLine>()
    var pendingTokenIdx = -1
    val pendingQuotedFileLines = mutableListOf<BufferedLine>()
    var quotedFileStateBefore: LineScannerState? = null

    fun flushPendingPackageLines(resolvedValid: Boolean) {
      if (pendingPackageLines.isEmpty()) return
      val first = pendingPackageLines.first()
      if (pendingTokenIdx in first.scanResult.tokens.indices) {
        first.scanResult.tokens[pendingTokenIdx].hasValidPackageArg = resolvedValid
      }
      for (buffered in pendingPackageLines) {
        onLine(buffered.rawLine, buildLineBannedAnalysis(buffered.rawLine, buffered.scanResult))
      }
      pendingPackageLines.clear()
      pendingTokenIdx = -1
    }

    fun flushPendingQuotedFileLines() {
      if (pendingQuotedFileLines.isEmpty()) return
      for (buffered in pendingQuotedFileLines) {
        onLine(buffered.rawLine, buildLineBannedAnalysis(buffered.rawLine, buffered.scanResult))
      }
      pendingQuotedFileLines.clear()
      quotedFileStateBefore = null
    }

    fun emitOrBufferNonQuotedLine(rawLine: String, scanResult: LineScanResult) {
      if (scanResult.resolvedPriorPackageValid != null) {
        flushPendingPackageLines(scanResult.resolvedPriorPackageValid)
      }
      if (pendingPackageLines.isNotEmpty()) {
        pendingPackageLines.add(BufferedLine(rawLine, scanResult))
      } else if (scanResult.pendingPackageTokenIndex >= 0) {
        pendingPackageLines.add(BufferedLine(rawLine, scanResult))
        pendingTokenIdx = scanResult.pendingPackageTokenIndex
      } else {
        onLine(rawLine, buildLineBannedAnalysis(rawLine, scanResult))
      }
    }

    for (rawLine in lines) {
      val stateBefore = if (pendingQuotedFileLines.isEmpty() || state.pendingArg == PendingArg.BANNED_FILE_IN_QUOTE) state.copy() else null
      val scanResult = scanLineDirectives(rawLine, state)
      if (scanResult.closedPriorQuotedFile) {
        flushPendingQuotedFileLines()
      }
      if (state.pendingArg == PendingArg.BANNED_FILE_IN_QUOTE) {
        if (scanResult.resolvedPriorPackageValid != null) {
          flushPendingPackageLines(scanResult.resolvedPriorPackageValid)
        }
        if (pendingQuotedFileLines.isEmpty()) {
          quotedFileStateBefore = stateBefore
        }
        pendingQuotedFileLines.add(BufferedLine(rawLine, scanResult))
      } else {
        emitOrBufferNonQuotedLine(rawLine, scanResult)
      }
    }

    if (pendingQuotedFileLines.isNotEmpty()) {
      val fallbackState = quotedFileStateBefore ?: LineScannerState()
      val unclosedLines = pendingQuotedFileLines.map { it.rawLine }
      pendingQuotedFileLines.clear()
      quotedFileStateBefore = null
      for (rawLine in unclosedLines) {
        val scanResult = scanLineDirectives(rawLine, fallbackState, allowMultiLineQuotedFile = false)
        emitOrBufferNonQuotedLine(rawLine, scanResult)
      }
    }
    flushPendingPackageLines(resolvedValid = false)
  }

  class DiscoveredIssue(val requiresArgumentInConsumerRules: Boolean, val globalOption: String, val errorMessage: String)

  /**
   * Checks consumer proguard file for invalid global options, used for validating locally defined consumer rules.
   *
   * These checks should be guarded by [BooleanOption.R8_GLOBAL_OPTIONS_IN_CONSUMER_RULES_DISALLOWED].
   *
   * Note that consumer files may not exist, since [BooleanOption.FAIL_ON_MISSING_PROGUARD_FILES] may be false.
   */
  fun validateConsumerRulesHasNoBannedGlobals(
    consumerKeepRulesFile: File,
    isDynamicFeature: Boolean,
    exceptionHandler: Consumer<DiscoveredIssue>,
  ) {
    if (!consumerKeepRulesFile.exists()) return

    consumerKeepRulesFile.useLines { lines ->
      forEachAnalyzedLine(lines) { _, analysis ->
        analysis.patterns.forEach { pattern ->
          exceptionHandler.accept(
            DiscoveredIssue(
              globalOption = pattern.option,
              requiresArgumentInConsumerRules = pattern.requiresArgumentInConsumerRules,
              errorMessage = pattern.asExceptionMessage(isDynamicFeature, consumerKeepRulesFile.path),
            )
          )
        }
      }
    }
  }

  /**
   * Loads consumer keep rules from an input stream to filter out unsupported global rules.
   *
   * These checks should be guarded by [BooleanOption.R8_GLOBAL_OPTIONS_IN_CONSUMER_RULES_DISALLOWED].
   *
   * Note that consumer files may not exist, since [BooleanOption.FAIL_ON_MISSING_PROGUARD_FILES] may be false.
   *
   * Note that the [InputStream] must not be closed so that more items can be read from the zip.
   */
  fun readConsumerKeepRulesRemovingBannedGlobals(inputStream: InputStream, shouldRemoveBannedGlobals: Boolean): String {
    return if (shouldRemoveBannedGlobals) {
      val output = StringBuilder()
      val lineSep = System.lineSeparator()
      // NOTE: we use lineSequence here to avoid closing the zip stream
      forEachAnalyzedLine(inputStream.bufferedReader().lineSequence()) { line, analysis ->
        val bannedPatterns = analysis.patterns
        val hasRemovedContinuationArg = analysis.removedContinuationArgStart >= 0
        if (bannedPatterns.isEmpty() && !hasRemovedContinuationArg) {
          output.append(line).append(lineSep)
        } else {
          var cursor = 0
          if (hasRemovedContinuationArg) {
            val argStart = analysis.removedContinuationArgStart
            var argEnd = analysis.removedContinuationArgEnd
            if (
              bannedPatterns.isEmpty() && analysis.effectiveEnd < line.length && line.substring(argEnd, analysis.effectiveEnd).isRuleBlank()
            ) {
              argEnd = line.length
            }
            val leadingWhitespace = line.substring(0, argStart)
            if (leadingWhitespace.isNotEmpty()) {
              output.append(leadingWhitespace)
            }
            output.append("# REMOVED CONSUMER RULE ARGUMENT: ").append(line, argStart, argEnd).append(lineSep)
            cursor = argEnd
          }
          for (pattern in bannedPatterns) {
            val rawPrefix = line.substring(cursor, pattern.startIndex)
            val prefix = if (cursor > 0) rawPrefix.trimStart { it.isRuleWhitespace() } else rawPrefix
            if (prefix.isNotEmpty()) {
              if (!prefix.isRuleBlank() && (pattern.endIndex < line.length || !prefix.last().isRuleWhitespace())) {
                output.append(prefix.trimEnd { it.isRuleWhitespace() }).append(lineSep)
              } else {
                output.append(prefix)
              }
            }
            output.append("# REMOVED CONSUMER RULE: ").append(line, pattern.startIndex, pattern.endIndex).append(lineSep)
            cursor = pattern.endIndex
          }
          val trailing = line.substring(cursor)
          if (!trailing.isRuleBlank()) {
            output.append(trailing.trimStart { it.isRuleWhitespace() }).append(lineSep)
          }
        }
      }
      output.toString()
    } else {
      inputStream.readBytes().decodeToString()
    }
  }
}
