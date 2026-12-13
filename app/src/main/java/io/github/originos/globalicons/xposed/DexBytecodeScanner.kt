package io.github.originos.globalicons.xposed

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile

/**
 * Pure-Kotlin structural DEX parser & Dalvik bytecode scanner with zero native/Android runtime
 * dependencies so it can be unit-tested on the JVM and executed inside Xposed hooks.
 *
 * Designed for scanning OriginOS `BBKLauncher2.apk` (and split APKs) once per APK update to
 * locate R8-obfuscated classes, methods, and fields by invariant log strings and structural
 * signatures.
 */
object DexBytecodeScanner {

    data class DexMethodMatch(
        val className: String,
        val classDescriptor: String,
        val methodName: String,
        val paramDescriptors: List<String>,
        val returnDescriptor: String,
        val isStatic: Boolean,
        val matchedAnchors: Set<String>
    )

    data class DexStaticFieldMatch(
        val className: String,
        val fieldName: String,
        val fieldTypeDescriptor: String
    )

    data class DexFieldAccess(
        val declaringClassDescriptor: String,
        val fieldName: String,
        val fieldTypeDescriptor: String,
        val isWrite: Boolean
    )

    data class DexMethodFieldWrites(
        val className: String,
        val methodName: String,
        val paramDescriptors: List<String>,
        val returnDescriptor: String,
        val isStatic: Boolean,
        val writtenFields: List<DexFieldAccess>
    )

    /**
     * Rule to extract `iget`/`iput` field references appearing inside a method after a specific
     * `const-string` literal (e.g. `toString()` log labels).
     */
    data class FieldTraceRule(
        val ruleId: String,
        val triggerString: String,
        val requiredClassDescriptor: String? = null
    )

    data class ClockStructFieldsResult(
        val structClassName: String,
        val dialField: String?,
        val hourField: String?,
        val minuteField: String?,
        val secondField: String?,
        val hourDrawableField: String?,
        val minuteDrawableField: String?,
        val secondDrawableField: String?
    )

    data class DexMethodSignature(
        val className: String,
        val classDescriptor: String,
        val methodName: String,
        val paramDescriptors: List<String>,
        val returnDescriptor: String,
        val isStatic: Boolean,
        val insnsCount: Int = 0
    )

    data class DexScanQuery(
        val anchorStrings: Set<String>,
        val fieldTraceRules: List<FieldTraceRule> = emptyList(),
        val staticFieldTypeDescriptors: Set<String> = emptySet(),
        val methodNameExactLookup: Set<String> = emptySet(),
        val trackInnerClassesOfAnchorClasses: Set<String> = emptySet(),
        val traceFieldWritesOfAnchorClasses: Set<String> = emptySet()
    )

    data class DexScanResult(
        val methodHits: List<DexMethodMatch>,
        val fieldTraces: Map<String, List<DexFieldAccess>>,
        val staticFieldsByType: Map<String, List<DexStaticFieldMatch>>,
        val methodsByExactName: Map<String, List<DexMethodSignature>>,
        val staticZeroArgMethodsByReturnType: Map<String, List<DexMethodSignature>>,
        val classMethods: Map<String, List<DexMethodSignature>>,
        val clockStructFields: ClockStructFieldsResult?,
        val methodFieldWrites: Map<String, List<DexMethodFieldWrites>> = emptyMap()
    )

    private const val ACC_STATIC = 0x0008
    private val DEX_ENTRY_REGEX = Regex("^classes\\d*\\.dex$")

    // Full Dalvik 256-entry instruction width table in 16-bit code units (DEX 035..041).
    private val OPCODE_WIDTHS = intArrayOf(
        // 0x00..0x0f
        1, 1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 1, 1, 1, 1, 1,
        // 0x10..0x1f
        1, 1, 1, 2, 3, 2, 2, 3, 5, 2, 2, 3, 2, 1, 1, 2,
        // 0x20..0x2f
        2, 1, 2, 2, 3, 3, 3, 1, 1, 2, 3, 3, 3, 2, 2, 2,
        // 0x30..0x3f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1,
        // 0x40..0x4f
        1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0x50..0x5f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0x60..0x6f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3,
        // 0x70..0x7f
        3, 3, 3, 1, 3, 3, 3, 3, 3, 1, 1, 1, 1, 1, 1, 1,
        // 0x80..0x8f
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0x90..0x9f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xa0..0xaf
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xb0..0xbf
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xc0..0xcf
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xd0..0xdf
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xe0..0xef
        2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xf0..0xff (0xfa..0xff: DEX 038+ invoke-polymorphic / invoke-custom / const-method-*)
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 4, 3, 3, 2, 2
    )

    fun scanApkFiles(apkPaths: List<String>, query: DexScanQuery): DexScanResult {
        val dexBuffers = ArrayList<ByteArray>()
        for (path in apkPaths) {
            if (path.isBlank()) continue
            val file = File(path)
            if (!file.exists() || !file.canRead()) continue
            ZipFile(file).use { zip ->
                val entries = zip.entries().asSequence()
                    .filter { !it.isDirectory && DEX_ENTRY_REGEX.matches(it.name) }
                    .sortedBy { dexSortKey(it.name) }
                    .toList()
                for (entry in entries) {
                    zip.getInputStream(entry).use { input ->
                        val out = ByteArrayOutputStream(entry.size.toInt().coerceAtLeast(4096))
                        input.copyTo(out)
                        dexBuffers.add(out.toByteArray())
                    }
                }
            }
        }
        return scanDexBytes(dexBuffers, query)
    }

    fun scanDexBytes(dexFiles: List<ByteArray>, query: DexScanQuery): DexScanResult {
        val methodHits = ArrayList<DexMethodMatch>()
        val fieldTraces = HashMap<String, List<DexFieldAccess>>()
        val staticFieldsByType = HashMap<String, MutableList<DexStaticFieldMatch>>()
        val methodsByExactName = HashMap<String, MutableList<DexMethodSignature>>()
        val staticZeroArgByReturn = HashMap<String, MutableList<DexMethodSignature>>()
        val classMethods = HashMap<String, MutableList<DexMethodSignature>>()
        val methodFieldWrites = HashMap<String, MutableList<DexMethodFieldWrites>>()
        var clockStructFields: ClockStructFieldsResult? = null

        val allWantedStrings = LinkedHashSet<String>(query.anchorStrings.size + query.fieldTraceRules.size + 4)
        allWantedStrings.addAll(query.anchorStrings)
        for (rule in query.fieldTraceRules) {
            allWantedStrings.add(rule.triggerString)
        }
        val clockTrigger = ", exploreClockStruct"
        val clockHourTrigger = ";hourBitmap "
        val clockSecondTrigger = "createExploreDynamic secondBitmap "
        val clockDialLogTrigger = "exploreDialBitmap "
        if (query.anchorStrings.contains(clockTrigger) || query.anchorStrings.contains(clockHourTrigger)) {
            allWantedStrings.add(clockTrigger)
            allWantedStrings.add(clockHourTrigger)
            allWantedStrings.add(clockSecondTrigger)
            allWantedStrings.add(clockDialLogTrigger)
        }

        val pendingMethodListClasses = HashSet<String>()
        val tempMatchedClasses = HashSet<String>()

        for (dexBytes in dexFiles) {
            val reader = DexReader.tryCreate(dexBytes) ?: continue

            val wantedIdToString = HashMap<Int, String>(allWantedStrings.size * 2)
            for (s in allWantedStrings) {
                val id = reader.findStringId(s)
                if (id >= 0) {
                    wantedIdToString[id] = s
                }
            }

            // Collect static fields matching requested type descriptors
            val wantedFieldTypeIds = HashMap<Int, String>()
            for (desc in query.staticFieldTypeDescriptors) {
                val strId = reader.findStringId(desc)
                if (strId >= 0) {
                    val typeId = reader.findTypeIdByStringId(strId)
                    if (typeId >= 0) {
                        wantedFieldTypeIds[typeId] = desc
                    }
                }
            }

            // Collect method_ids matching exact names requested (e.g. isAppOpenOrCloseAnimationRunning)
            val exactNameStrIds = HashMap<Int, String>()
            for (name in query.methodNameExactLookup) {
                val id = reader.findStringId(name)
                if (id >= 0) {
                    exactNameStrIds[id] = name
                }
            }

            val hitClassDescriptorsInThisDex = HashSet<String>()
            val fieldWriteTraceClassDescs = HashSet<String>()
            var clockMethodContext: ClockTraceContext? = null

            for (classDefIdx in 0 until reader.classDefsSize) {
                val classDataOff = reader.readClassDataOff(classDefIdx)
                val classTypeIdx = reader.readClassTypeIdx(classDefIdx)
                val classDesc = reader.readTypeDescriptor(classTypeIdx)
                val className = descriptorToClassName(classDesc)

                if (classDataOff == 0) continue
                reader.seek(classDataOff)

                val staticFieldsSize = reader.readUleb128()
                val instanceFieldsSize = reader.readUleb128()
                val directMethodsSize = reader.readUleb128()
                val virtualMethodsSize = reader.readUleb128()

                // Static fields
                var fieldIdx = 0
                for (i in 0 until staticFieldsSize) {
                    fieldIdx += reader.readUleb128()
                    reader.readUleb128() // access_flags
                    if (wantedFieldTypeIds.isNotEmpty()) {
                        val fieldTypeIdx = reader.readFieldTypeIdx(fieldIdx)
                        val matchedTypeDesc = wantedFieldTypeIds[fieldTypeIdx]
                        if (matchedTypeDesc != null) {
                            val fieldName = reader.readFieldName(fieldIdx)
                            staticFieldsByType.getOrPut(matchedTypeDesc) { ArrayList() }
                                .add(DexStaticFieldMatch(className, fieldName, matchedTypeDesc))
                        }
                    }
                }

                // Skip instance fields
                for (i in 0 until instanceFieldsSize) {
                    reader.readUleb128()
                    reader.readUleb128()
                }

                val isPinnedClass = className == "com.bbk.launcher2.launcherCommon.util.q" ||
                    className == "com.bbk.launcher2.data.loading.LauncherLoadManager" ||
                    className == "com.bbk.launcher2.icon.ItemIcon" ||
                    className == "com.bbk.launcher2.icon.morph.MorphItemIcon"

                val totalMethods = directMethodsSize + virtualMethodsSize
                var methodIdx = 0
                for (m in 0 until totalMethods) {
                    if (m == directMethodsSize) {
                        methodIdx = 0
                    }
                    methodIdx += reader.readUleb128()
                    val accessFlags = reader.readUleb128()
                    val codeOff = reader.readUleb128()

                    val isStatic = (accessFlags and ACC_STATIC) != 0
                    val methodNameIdx = reader.readMethodNameIdx(methodIdx)
                    val exactName = exactNameStrIds[methodNameIdx]

                    // Check static zero-arg methods with object return descriptor (e.g. f4.d.O())
                    val protoIdx = reader.readMethodProtoIdx(methodIdx)
                    val paramCount = reader.readProtoParamCount(protoIdx)
                    val insnsCount = if (codeOff != 0) reader.readCodeInsnsSize(codeOff) else 0

                    if (exactName != null || isPinnedClass || (isStatic && paramCount == 0)) {
                        val methodName = reader.readString(methodNameIdx)
                        val params = reader.readProtoParamDescriptors(protoIdx)
                        val retDesc = reader.readProtoReturnDescriptor(protoIdx)
                        val sig = DexMethodSignature(
                            className = className,
                            classDescriptor = classDesc,
                            methodName = methodName,
                            paramDescriptors = params,
                            returnDescriptor = retDesc,
                            isStatic = isStatic,
                            insnsCount = insnsCount
                        )
                        if (exactName != null) {
                            methodsByExactName.getOrPut(exactName) { ArrayList() }.add(sig)
                        }
                        if (isStatic && paramCount == 0 && retDesc.startsWith("L")) {
                            staticZeroArgByReturn.getOrPut(retDesc) { ArrayList() }.add(sig)
                        }
                        if (isPinnedClass) {
                            classMethods.getOrPut(className) { ArrayList() }.add(sig)
                        }
                    }

                    if (codeOff == 0 || wantedIdToString.isEmpty()) continue

                    val matchedStringsInMethod = scanCodeItemStrings(reader, codeOff, wantedIdToString)
                    if (matchedStringsInMethod.isEmpty()) continue

                    val methodName = reader.readMethodName(methodIdx)
                    val params = reader.readProtoParamDescriptors(protoIdx)
                    val retDesc = reader.readProtoReturnDescriptor(protoIdx)

                    val anchorHits = matchedStringsInMethod.filterTo(LinkedHashSet()) {
                        query.anchorStrings.contains(it)
                    }
                    if (anchorHits.isNotEmpty()) {
                        methodHits.add(
                            DexMethodMatch(
                                className = className,
                                classDescriptor = classDesc,
                                methodName = methodName,
                                paramDescriptors = params,
                                returnDescriptor = retDesc,
                                isStatic = isStatic,
                                matchedAnchors = anchorHits
                            )
                        )
                        hitClassDescriptorsInThisDex.add(classDesc)
                        for (a in anchorHits) {
                            if (query.trackInnerClassesOfAnchorClasses.contains(a)) {
                                tempMatchedClasses.add(classDesc)
                            }
                            if (query.traceFieldWritesOfAnchorClasses.contains(a)) {
                                fieldWriteTraceClassDescs.add(classDesc)
                            }
                        }
                    }

                    // Run detailed field tracing ONLY on the tiny handful of methods hitting trace triggers
                    for (rule in query.fieldTraceRules) {
                        if (matchedStringsInMethod.contains(rule.triggerString)) {
                            if (rule.requiredClassDescriptor == null || rule.requiredClassDescriptor == classDesc) {
                                val accesses = traceFieldAccessesAfterString(
                                    reader = reader,
                                    codeOff = codeOff,
                                    triggerString = rule.triggerString,
                                    wantedStringMap = wantedIdToString
                                )
                                if (accesses.isNotEmpty()) {
                                    fieldTraces[rule.ruleId] = accesses
                                }
                            }
                        }
                    }

                    if (matchedStringsInMethod.contains(clockTrigger) &&
                        matchedStringsInMethod.contains(clockHourTrigger)
                    ) {
                        clockMethodContext = extractClockTraceContext(
                            reader = reader,
                            codeOff = codeOff,
                            ownerClassDesc = classDesc,
                            wantedStringMap = wantedIdToString
                        )
                    }
                }
            }

            // Collect all inner classes ($*) of tracked classes (e.g. OriginFolderAnimManager$c / $e)
            if (tempMatchedClasses.isNotEmpty()) {
                for (outerDesc in tempMatchedClasses) {
                    val outerPrefix = outerDesc.removeSuffix(";") + "$"
                    pendingMethodListClasses.add(outerPrefix)
                }
            }
            if (pendingMethodListClasses.isNotEmpty() || clockMethodContext != null || fieldWriteTraceClassDescs.isNotEmpty()) {
                for (classDefIdx in 0 until reader.classDefsSize) {
                    val classTypeIdx = reader.readClassTypeIdx(classDefIdx)
                    val classDesc = reader.readTypeDescriptor(classTypeIdx)
                    val classDataOff = reader.readClassDataOff(classDefIdx)
                    if (classDataOff == 0) continue

                    val isTrackedInner = pendingMethodListClasses.any { classDesc.startsWith(it) }
                    val isClockStructClass = clockMethodContext != null &&
                        classDesc == clockMethodContext.structClassDesc
                    val isFieldWriteTarget = fieldWriteTraceClassDescs.contains(classDesc)

                    if (!isTrackedInner && !isClockStructClass && !isFieldWriteTarget) continue

                    if (isTrackedInner) {
                        val className = descriptorToClassName(classDesc)
                        val list = classMethods.getOrPut(className) { ArrayList() }
                        reader.seek(classDataOff)
                        val sf = reader.readUleb128()
                        val inf = reader.readUleb128()
                        val dm = reader.readUleb128()
                        val vm = reader.readUleb128()
                        for (i in 0 until (sf + inf)) {
                            reader.readUleb128(); reader.readUleb128()
                        }
                        var mIdx = 0
                        for (m in 0 until (dm + vm)) {
                            if (m == dm) mIdx = 0
                            mIdx += reader.readUleb128()
                            val flags = reader.readUleb128()
                            val cOff = reader.readUleb128()
                            val pIdx = reader.readMethodProtoIdx(mIdx)
                            list.add(
                                DexMethodSignature(
                                    className = className,
                                    classDescriptor = classDesc,
                                    methodName = reader.readMethodName(mIdx),
                                    paramDescriptors = reader.readProtoParamDescriptors(pIdx),
                                    returnDescriptor = reader.readProtoReturnDescriptor(pIdx),
                                    isStatic = (flags and ACC_STATIC) != 0,
                                    insnsCount = if (cOff != 0) reader.readCodeInsnsSize(cOff) else 0
                                )
                            )
                        }
                    }

                    if (isFieldWriteTarget) {
                        val className = descriptorToClassName(classDesc)
                        val list = methodFieldWrites.getOrPut(className) { ArrayList() }
                        reader.seek(classDataOff)
                        val sf = reader.readUleb128()
                        val inf = reader.readUleb128()
                        val dm = reader.readUleb128()
                        val vm = reader.readUleb128()
                        for (i in 0 until (sf + inf)) {
                            reader.readUleb128(); reader.readUleb128()
                        }
                        var mIdx = 0
                        for (m in 0 until (dm + vm)) {
                            if (m == dm) mIdx = 0
                            mIdx += reader.readUleb128()
                            val flags = reader.readUleb128()
                            val cOff = reader.readUleb128()
                            if (cOff == 0) continue
                            val writes = collectInstanceFieldWrites(reader, cOff)
                            if (writes.isNotEmpty()) {
                                val pIdx = reader.readMethodProtoIdx(mIdx)
                                list.add(
                                    DexMethodFieldWrites(
                                        className = className,
                                        methodName = reader.readMethodName(mIdx),
                                        paramDescriptors = reader.readProtoParamDescriptors(pIdx),
                                        returnDescriptor = reader.readProtoReturnDescriptor(pIdx),
                                        isStatic = (flags and ACC_STATIC) != 0,
                                        writtenFields = writes
                                    )
                                )
                            }
                        }
                    }

                    if (isClockStructClass && clockStructFields == null) {
                        clockStructFields = resolveClockStructFieldsFromClass(
                            reader = reader,
                            classDataOff = classDataOff,
                            ctx = clockMethodContext!!
                        )
                    }
                }
            }
        }

        // Convert MutableList maps to List maps cleanly
        return DexScanResult(
            methodHits = methodHits,
            fieldTraces = fieldTraces,
            staticFieldsByType = staticFieldsByType,
            methodsByExactName = methodsByExactName,
            staticZeroArgMethodsByReturnType = staticZeroArgByReturn,
            classMethods = classMethods,
            clockStructFields = clockStructFields,
            methodFieldWrites = methodFieldWrites
        )
    }

    private fun scanCodeItemStrings(
        reader: DexReader,
        codeOff: Int,
        wantedIdToString: Map<Int, String>
    ): Set<String> {
        val insnsSize = reader.readU32(codeOff + 12)
        if (insnsSize <= 0 || insnsSize > 65536) return emptySet()
        val insnsStart = codeOff + 16
        val insnsEnd = insnsStart + insnsSize * 2
        if (insnsEnd > reader.size) return emptySet()

        var hits: LinkedHashSet<String>? = null
        var pos = insnsStart
        while (pos < insnsEnd) {
            val unit = reader.readU16(pos)
            val widthUnits = instructionWidthUnits(reader, pos, unit)
            if (widthUnits <= 0) break

            val op = unit and 0xFF
            if (op == 0x1a) { // const-string
                if (pos + 4 <= insnsEnd) {
                    val strId = reader.readU16(pos + 2)
                    val matched = wantedIdToString[strId]
                    if (matched != null) {
                        val set = hits ?: LinkedHashSet<String>(4).also { hits = it }
                        set.add(matched)
                    }
                }
            } else if (op == 0x1b) { // const-string/jumbo
                if (pos + 6 <= insnsEnd) {
                    val strId = reader.readU32(pos + 2)
                    val matched = wantedIdToString[strId]
                    if (matched != null) {
                        val set = hits ?: LinkedHashSet<String>(4).also { hits = it }
                        set.add(matched)
                    }
                }
            }
            pos += widthUnits * 2
        }
        return hits ?: emptySet()
    }

    private fun traceFieldAccessesAfterString(
        reader: DexReader,
        codeOff: Int,
        triggerString: String,
        wantedStringMap: Map<Int, String>
    ): List<DexFieldAccess> {
        val insnsSize = reader.readU32(codeOff + 12)
        if (insnsSize <= 0 || insnsSize > 65536) return emptyList()
        val insnsStart = codeOff + 16
        val insnsEnd = insnsStart + insnsSize * 2
        if (insnsEnd > reader.size) return emptyList()

        val result = ArrayList<DexFieldAccess>()
        var triggered = false
        var pos = insnsStart
        while (pos < insnsEnd) {
            val unit = reader.readU16(pos)
            val widthUnits = instructionWidthUnits(reader, pos, unit)
            if (widthUnits <= 0) break

            val op = unit and 0xFF
            if (op == 0x1a && pos + 4 <= insnsEnd) {
                val s = wantedStringMap[reader.readU16(pos + 2)]
                if (s == triggerString) {
                    triggered = true
                }
            } else if (op == 0x1b && pos + 6 <= insnsEnd) {
                val s = wantedStringMap[reader.readU32(pos + 2)]
                if (s == triggerString) {
                    triggered = true
                }
            } else if (triggered && pos + 4 <= insnsEnd && op in 0x52..0x5f) {
                val fieldId = reader.readU16(pos + 2)
                val ownerDesc = reader.readFieldClassDescriptor(fieldId)
                val fieldName = reader.readFieldName(fieldId)
                val fieldType = reader.readFieldTypeDescriptor(fieldId)
                result.add(
                    DexFieldAccess(
                        declaringClassDescriptor = ownerDesc,
                        fieldName = fieldName,
                        fieldTypeDescriptor = fieldType,
                        isWrite = op >= 0x59
                    )
                )
                if (result.size >= 16) break
            }
            pos += widthUnits * 2
        }
        return result
    }

    private fun collectInstanceFieldWrites(
        reader: DexReader,
        codeOff: Int
    ): List<DexFieldAccess> {
        val insnsSize = reader.readU32(codeOff + 12)
        if (insnsSize <= 0 || insnsSize > 65536) return emptyList()
        val insnsStart = codeOff + 16
        val insnsEnd = insnsStart + insnsSize * 2
        if (insnsEnd > reader.size) return emptyList()

        var result: ArrayList<DexFieldAccess>? = null
        var pos = insnsStart
        while (pos < insnsEnd) {
            val unit = reader.readU16(pos)
            val widthUnits = instructionWidthUnits(reader, pos, unit)
            if (widthUnits <= 0) break

            val op = unit and 0xFF
            if (op in 0x59..0x5f && pos + 4 <= insnsEnd) {
                val fieldId = reader.readU16(pos + 2)
                val ownerDesc = reader.readFieldClassDescriptor(fieldId)
                val fieldName = reader.readFieldName(fieldId)
                val fieldType = reader.readFieldTypeDescriptor(fieldId)
                val list = result ?: ArrayList<DexFieldAccess>(4).also { result = it }
                list.add(
                    DexFieldAccess(
                        declaringClassDescriptor = ownerDesc,
                        fieldName = fieldName,
                        fieldTypeDescriptor = fieldType,
                        isWrite = true
                    )
                )
            }
            pos += widthUnits * 2
        }
        return result ?: emptyList()
    }

    private data class MethodRef(
        val classDesc: String,
        val methodName: String,
        val returnDesc: String,
        val isStatic: Boolean
    )

    private data class ClockTraceContext(
        val structClassDesc: String,
        val bitmapGettersOrFieldsBeforeLog: List<String>,
        val drawableSettersOrFieldsBeforeEnd: List<String>
    )

    private fun extractClockTraceContext(
        reader: DexReader,
        codeOff: Int,
        ownerClassDesc: String,
        wantedStringMap: Map<Int, String>
    ): ClockTraceContext? {
        val ownerPrefix = ownerClassDesc.removeSuffix(";") + "$"
        val insnsSize = reader.readU32(codeOff + 12)
        if (insnsSize <= 0 || insnsSize > 65536) return null
        val insnsStart = codeOff + 16
        val insnsEnd = insnsStart + insnsSize * 2
        if (insnsEnd > reader.size) return null

        var detectedStructClassDesc: String? = null
        val bitmapOps = ArrayList<String>()
        val drawableWriteOps = ArrayList<String>()
        var hitSecondLog = false
        var hitDialLog = false

        var pos = insnsStart
        while (pos < insnsEnd) {
            val unit = reader.readU16(pos)
            val widthUnits = instructionWidthUnits(reader, pos, unit)
            if (widthUnits <= 0) break

            val op = unit and 0xFF
            if ((op == 0x1a && pos + 4 <= insnsEnd) || (op == 0x1b && pos + 6 <= insnsEnd)) {
                val strId = if (op == 0x1a) reader.readU16(pos + 2) else reader.readU32(pos + 2)
                when (wantedStringMap[strId]) {
                    "createExploreDynamic secondBitmap " -> hitSecondLog = true
                    "exploreDialBitmap " -> hitDialLog = true
                }
            } else if ((op == 0x6e || op == 0x71 || op == 0x74 || op == 0x77) && pos + 6 <= insnsEnd) {
                val mId = reader.readU16(pos + 2)
                val targetCls = reader.readMethodClassDescriptor(mId)
                if (targetCls.startsWith(ownerPrefix)) {
                    val mName = reader.readMethodName(mId)
                    val protoIdx = reader.readMethodProtoIdx(mId)
                    val retDesc = reader.readProtoReturnDescriptor(protoIdx)
                    val paramCount = reader.readProtoParamCount(protoIdx)
                    if (retDesc == "Landroid/graphics/Bitmap;" && paramCount in 0..1 && !hitSecondLog) {
                        detectedStructClassDesc = targetCls
                        bitmapOps.add("M:$mName")
                    } else if (hitSecondLog && !hitDialLog &&
                        paramCount == 2 &&
                        (op == 0x71 || op == 0x77)
                    ) {
                        val params = reader.readProtoParamDescriptors(protoIdx)
                        if (params.size == 2 && params[1] != "Landroid/graphics/Bitmap;") {
                            detectedStructClassDesc = targetCls
                            drawableWriteOps.add("M:$mName")
                        }
                    }
                }
            } else if ((op == 0x54 || op == 0x5b) && pos + 4 <= insnsEnd) {
                val fId = reader.readU16(pos + 2)
                val targetCls = reader.readFieldClassDescriptor(fId)
                if (targetCls.startsWith(ownerPrefix)) {
                    val fName = reader.readFieldName(fId)
                    val fType = reader.readFieldTypeDescriptor(fId)
                    if (op == 0x54 && fType == "Landroid/graphics/Bitmap;" && !hitSecondLog) {
                        detectedStructClassDesc = targetCls
                        bitmapOps.add("F:$fName")
                    } else if (op == 0x5b && hitSecondLog && !hitDialLog &&
                        fType != "Landroid/graphics/Bitmap;" && fType.startsWith("L")
                    ) {
                        detectedStructClassDesc = targetCls
                        drawableWriteOps.add("F:$fName")
                    }
                }
            }
            pos += widthUnits * 2
        }

        val structDesc = detectedStructClassDesc ?: return null
        return ClockTraceContext(
            structClassDesc = structDesc,
            bitmapGettersOrFieldsBeforeLog = bitmapOps.distinct(),
            drawableSettersOrFieldsBeforeEnd = drawableWriteOps.takeLast(3)
        )
    }

    private fun resolveClockStructFieldsFromClass(
        reader: DexReader,
        classDataOff: Int,
        ctx: ClockTraceContext
    ): ClockStructFieldsResult {
        val syntheticTargetField = HashMap<String, String>()
        reader.seek(classDataOff)
        val sf = reader.readUleb128()
        val inf = reader.readUleb128()
        val dm = reader.readUleb128()
        val vm = reader.readUleb128()
        for (i in 0 until (sf + inf)) {
            reader.readUleb128(); reader.readUleb128()
        }
        var mIdx = 0
        for (m in 0 until (dm + vm)) {
            if (m == dm) mIdx = 0
            mIdx += reader.readUleb128()
            reader.readUleb128() // access
            val cOff = reader.readUleb128()
            if (cOff != 0) {
                val fieldAccessed = extractSingleFieldFromTinyMethod(reader, cOff, ctx.structClassDesc)
                if (fieldAccessed != null) {
                    syntheticTargetField[reader.readMethodName(mIdx)] = fieldAccessed
                }
            }
        }

        fun resolveOp(opTag: String): String? {
            return if (opTag.startsWith("F:")) {
                opTag.substring(2)
            } else if (opTag.startsWith("M:")) {
                syntheticTargetField[opTag.substring(2)]
            } else {
                null
            }
        }

        val resolvedBitmaps = ctx.bitmapGettersOrFieldsBeforeLog.mapNotNull(::resolveOp)
        val resolvedDrawables = ctx.drawableSettersOrFieldsBeforeEnd.mapNotNull(::resolveOp)

        return ClockStructFieldsResult(
            structClassName = descriptorToClassName(ctx.structClassDesc),
            dialField = resolvedBitmaps.getOrNull(0),
            hourField = resolvedBitmaps.getOrNull(1),
            minuteField = resolvedBitmaps.getOrNull(2),
            secondField = resolvedBitmaps.getOrNull(3),
            hourDrawableField = resolvedDrawables.getOrNull(0),
            minuteDrawableField = resolvedDrawables.getOrNull(1),
            secondDrawableField = resolvedDrawables.getOrNull(2)
        )
    }

    private fun extractSingleFieldFromTinyMethod(
        reader: DexReader,
        codeOff: Int,
        expectedClassDesc: String
    ): String? {
        val insnsSize = reader.readU32(codeOff + 12)
        if (insnsSize <= 0 || insnsSize > 16) return null
        val insnsStart = codeOff + 16
        val insnsEnd = insnsStart + insnsSize * 2
        if (insnsEnd > reader.size) return null
        var pos = insnsStart
        var found: String? = null
        while (pos < insnsEnd) {
            val unit = reader.readU16(pos)
            val widthUnits = instructionWidthUnits(reader, pos, unit)
            if (widthUnits <= 0) break
            val op = unit and 0xFF
            if (op in 0x52..0x5f && pos + 4 <= insnsEnd) {
                val fId = reader.readU16(pos + 2)
                if (reader.readFieldClassDescriptor(fId) == expectedClassDesc) {
                    if (found != null) return null // more than one field access
                    found = reader.readFieldName(fId)
                }
            }
            pos += widthUnits * 2
        }
        return found
    }

    private fun instructionWidthUnits(reader: DexReader, pos: Int, unit: Int): Int {
        return when (unit) {
            0x0100 -> { // packed-switch-payload
                val size = reader.readU16(pos + 2)
                size * 2 + 4
            }
            0x0200 -> { // sparse-switch-payload
                val size = reader.readU16(pos + 2)
                size * 4 + 2
            }
            0x0300 -> { // fill-array-data-payload
                val elemWidth = reader.readU16(pos + 2)
                val size = reader.readU32(pos + 4)
                ((size * elemWidth + 1) / 2) + 4
            }
            else -> OPCODE_WIDTHS[unit and 0xFF]
        }
    }

    internal fun descriptorToClassName(desc: String): String {
        return if (desc.startsWith("L") && desc.endsWith(";") && desc.length >= 3) {
            desc.substring(1, desc.length - 1).replace('/', '.')
        } else {
            desc
        }
    }

    private fun dexSortKey(name: String): Int {
        if (name == "classes.dex") return 1
        val digits = name.removePrefix("classes").removeSuffix(".dex")
        return digits.toIntOrNull() ?: Int.MAX_VALUE
    }

    private class DexReader private constructor(private val data: ByteArray) {
        val size: Int = data.size
        private var pos: Int = 0

        val stringIdsSize: Int = readU32(0x38)
        private val stringIdsOff: Int = readU32(0x3c)
        val typeIdsSize: Int = readU32(0x40)
        private val typeIdsOff: Int = readU32(0x44)
        private val protoIdsSize: Int = readU32(0x48)
        private val protoIdsOff: Int = readU32(0x4c)
        private val fieldIdsSize: Int = readU32(0x50)
        private val fieldIdsOff: Int = readU32(0x54)
        private val methodIdsSize: Int = readU32(0x58)
        private val methodIdsOff: Int = readU32(0x5c)
        val classDefsSize: Int = readU32(0x60)
        private val classDefsOff: Int = readU32(0x64)

        fun seek(offset: Int) {
            pos = offset
        }

        fun readU8(off: Int): Int = data[off].toInt() and 0xFF

        fun readU16(off: Int): Int {
            return (data[off].toInt() and 0xFF) or
                ((data[off + 1].toInt() and 0xFF) shl 8)
        }

        fun readU32(off: Int): Int {
            return (data[off].toInt() and 0xFF) or
                ((data[off + 1].toInt() and 0xFF) shl 8) or
                ((data[off + 2].toInt() and 0xFF) shl 16) or
                ((data[off + 3].toInt() and 0xFF) shl 24)
        }

        fun readUleb128(): Int {
            var result = 0
            var shift = 0
            while (pos < size) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return result
        }

        fun readString(stringIdx: Int): String {
            if (stringIdx !in 0 until stringIdsSize) return ""
            val strDataOff = readU32(stringIdsOff + stringIdx * 4)
            if (strDataOff <= 0 || strDataOff >= size) return ""
            var p = strDataOff
            // Skip ULEB128 utf16_size
            while (p < size && (data[p].toInt() and 0x80) != 0) {
                p++
            }
            p++
            if (p >= size) return ""
            val sb = StringBuilder()
            while (p < size) {
                val a = data[p++].toInt() and 0xFF
                if (a == 0) break
                when {
                    a < 0x80 -> sb.append(a.toChar())
                    (a and 0xE0) == 0xC0 -> {
                        if (p >= size) break
                        val b = data[p++].toInt() and 0xFF
                        sb.append((((a and 0x1F) shl 6) or (b and 0x3F)).toChar())
                    }
                    (a and 0xF0) == 0xE0 -> {
                        if (p + 1 >= size) break
                        val b = data[p++].toInt() and 0xFF
                        val c = data[p++].toInt() and 0xFF
                        sb.append((((a and 0x0F) shl 12) or ((b and 0x3F) shl 6) or (c and 0x3F)).toChar())
                    }
                    else -> sb.append('\uFFFD')
                }
            }
            return sb.toString()
        }

        fun findStringId(target: String): Int {
            var low = 0
            var high = stringIdsSize - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val cmp = compareStringId(mid, target)
                when {
                    cmp < 0 -> low = mid + 1
                    cmp > 0 -> high = mid - 1
                    else -> return mid
                }
            }
            return -1
        }

        private fun compareStringId(stringIdx: Int, target: String): Int {
            val strDataOff = readU32(stringIdsOff + stringIdx * 4)
            if (strDataOff <= 0 || strDataOff >= size) return -1
            var p = strDataOff
            while (p < size && (data[p].toInt() and 0x80) != 0) {
                p++
            }
            p++
            var ti = 0
            val tLen = target.length
            while (p < size) {
                val a = data[p++].toInt() and 0xFF
                if (a == 0) {
                    return if (ti == tLen) 0 else -1
                }
                val ch: Int = when {
                    a < 0x80 -> a
                    (a and 0xE0) == 0xC0 -> {
                        if (p >= size) return -1
                        val b = data[p++].toInt() and 0xFF
                        ((a and 0x1F) shl 6) or (b and 0x3F)
                    }
                    (a and 0xF0) == 0xE0 -> {
                        if (p + 1 >= size) return -1
                        val b = data[p++].toInt() and 0xFF
                        val c = data[p++].toInt() and 0xFF
                        ((a and 0x0F) shl 12) or ((b and 0x3F) shl 6) or (c and 0x3F)
                    }
                    else -> 0xFFFD
                }
                if (ti >= tLen) return 1
                val tCh = target[ti++].code
                if (ch != tCh) return ch - tCh
            }
            return if (ti == tLen) 0 else -1
        }

        fun readTypeDescriptor(typeIdx: Int): String {
            if (typeIdx !in 0 until typeIdsSize) return ""
            return readString(readU32(typeIdsOff + typeIdx * 4))
        }

        fun findTypeIdByStringId(targetStrId: Int): Int {
            var low = 0
            var high = typeIdsSize - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val sId = readU32(typeIdsOff + mid * 4)
                when {
                    sId < targetStrId -> low = mid + 1
                    sId > targetStrId -> high = mid - 1
                    else -> return mid
                }
            }
            return -1
        }

        fun readClassTypeIdx(classDefIdx: Int): Int = readU32(classDefsOff + classDefIdx * 32)
        fun readClassDataOff(classDefIdx: Int): Int = readU32(classDefsOff + classDefIdx * 32 + 24)

        fun readFieldClassDescriptor(fieldIdx: Int): String {
            if (fieldIdx !in 0 until fieldIdsSize) return ""
            return readTypeDescriptor(readU16(fieldIdsOff + fieldIdx * 8))
        }

        fun readFieldTypeIdx(fieldIdx: Int): Int {
            if (fieldIdx !in 0 until fieldIdsSize) return -1
            return readU16(fieldIdsOff + fieldIdx * 8 + 2)
        }

        fun readFieldTypeDescriptor(fieldIdx: Int): String {
            return readTypeDescriptor(readFieldTypeIdx(fieldIdx))
        }

        fun readFieldName(fieldIdx: Int): String {
            if (fieldIdx !in 0 until fieldIdsSize) return ""
            return readString(readU32(fieldIdsOff + fieldIdx * 8 + 4))
        }

        fun readMethodClassDescriptor(methodIdx: Int): String {
            if (methodIdx !in 0 until methodIdsSize) return ""
            return readTypeDescriptor(readU16(methodIdsOff + methodIdx * 8))
        }

        fun readMethodProtoIdx(methodIdx: Int): Int {
            if (methodIdx !in 0 until methodIdsSize) return -1
            return readU16(methodIdsOff + methodIdx * 8 + 2)
        }

        fun readMethodNameIdx(methodIdx: Int): Int {
            if (methodIdx !in 0 until methodIdsSize) return -1
            return readU32(methodIdsOff + methodIdx * 8 + 4)
        }

        fun readMethodName(methodIdx: Int): String = readString(readMethodNameIdx(methodIdx))

        fun readProtoReturnDescriptor(protoIdx: Int): String {
            if (protoIdx !in 0 until protoIdsSize) return ""
            return readTypeDescriptor(readU32(protoIdsOff + protoIdx * 12 + 4))
        }

        fun readProtoParamCount(protoIdx: Int): Int {
            if (protoIdx !in 0 until protoIdsSize) return 0
            val paramsOff = readU32(protoIdsOff + protoIdx * 12 + 8)
            if (paramsOff == 0) return 0
            return readU32(paramsOff)
        }

        fun readProtoParamDescriptors(protoIdx: Int): List<String> {
            if (protoIdx !in 0 until protoIdsSize) return emptyList()
            val paramsOff = readU32(protoIdsOff + protoIdx * 12 + 8)
            if (paramsOff == 0) return emptyList()
            val count = readU32(paramsOff)
            if (count <= 0 || count > 255) return emptyList()
            val list = ArrayList<String>(count)
            for (i in 0 until count) {
                list.add(readTypeDescriptor(readU16(paramsOff + 4 + i * 2)))
            }
            return list
        }

        fun readCodeInsnsSize(codeOff: Int): Int {
            if (codeOff <= 0 || codeOff + 16 > size) return 0
            return readU32(codeOff + 12)
        }

        companion object {
            fun tryCreate(bytes: ByteArray): DexReader? {
                if (bytes.size < 0x70) return null
                // Magic "dex\n"
                if (bytes[0] != 0x64.toByte() ||
                    bytes[1] != 0x65.toByte() ||
                    bytes[2] != 0x78.toByte() ||
                    bytes[3] != 0x0A.toByte()
                ) {
                    return null
                }
                return DexReader(bytes)
            }
        }
    }
}
