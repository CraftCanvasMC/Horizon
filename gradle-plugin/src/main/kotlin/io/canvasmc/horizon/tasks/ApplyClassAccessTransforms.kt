/*
 * This file is part of the paperweight gradle plugin.
 *
 * paperweight is a Gradle plugin for the PaperMC project.
 *
 * Copyright (c) 2023 Kyle Wood (DenWav)
 *                    Contributors
 *
 * This library is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation;
 * version 2.1 only, no later versions.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this library; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301
 * USA
 */

package io.canvasmc.horizon.tasks

import io.canvasmc.horizon.util.*
import org.cadixdev.at.AccessChange
import org.cadixdev.at.AccessTransform
import org.cadixdev.at.AccessTransformSet
import org.cadixdev.at.ModifierChange
import org.cadixdev.at.io.AccessTransformFormats
import org.cadixdev.atlas.Atlas
import org.cadixdev.atlas.AtlasTransformerContext
import org.cadixdev.bombe.analysis.InheritanceProvider
import org.cadixdev.bombe.asm.analysis.ClassProviderInheritanceProvider
import org.cadixdev.bombe.asm.jar.ClassProvider
import org.cadixdev.bombe.jar.JarClassEntry
import org.cadixdev.bombe.jar.JarEntryTransformer
import org.cadixdev.bombe.type.signature.MethodSignature
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.kotlin.dsl.*
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkQueue
import org.gradle.workers.WorkerExecutor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.io.path.*
import kotlin.system.measureNanoTime

fun applyAccessTransform(
    inputJarPath: Path,
    outputJarPath: Path,
    atFilePath: Path,
    logFilePath: Path,
    validate: Boolean,
    jvmArgs: List<String> = listOf("-Xmx1G"),
    workerExecutor: WorkerExecutor,
    launcher: JavaLauncher
): WorkQueue {
    ensureParentExists(outputJarPath, logFilePath)
    ensureDeleted(outputJarPath, logFilePath)

    val queue = workerExecutor.processIsolation {
        forkOptions.jvmArgs(jvmArgs)
        forkOptions.executable(launcher.executablePath.path.absolutePathString())
    }

    queue.submit(ApplyClassAccessTransforms.AtlasAction::class) {
        inputJar.set(inputJarPath)
        atFile.set(atFilePath)
        outputJar.set(outputJarPath)
        logFile.set(logFilePath)
        validateATs.set(validate)
    }

    return queue
}

@CacheableTask
abstract class ApplyClassAccessTransforms : JavaLauncherTask() {

    @get:Classpath
    abstract val inputJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val atFile: RegularFileProperty

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @get:Input
    abstract val validateATs: Property<Boolean>

    @get:Internal
    abstract val jvmargs: ListProperty<String>

    @get:Inject
    abstract val workerExecutor: WorkerExecutor

    @get:Internal
    abstract val timeSpent: Property<Long>

    override fun init() {
        super.init()

        jvmargs.convention(listOf("-Xmx1G"))
        outputJar.convention(defaultOutput())
    }

    @TaskAction
    fun run() {
        if (atFile.path.readText().isNotBlank()) {
            val generatedIn = measureNanoTime {
                applyAccessTransform(
                    inputJarPath = inputJar.path,
                    outputJarPath = outputJar.path,
                    atFilePath = atFile.path,
                    logFilePath = temporaryDir.resolve("log.txt").toPath(),
                    validate = validateATs.get(),
                    jvmArgs = jvmargs.get(),
                    workerExecutor = workerExecutor,
                    launcher = launcher.get()
                ).await()
            }
            timeSpent.set(generatedIn)
            println("Done in ${formatNs(timeSpent.get())}!")
        } else {
            inputJar.path.copyTo(outputJar.path.cleanFile())
        }
    }

    abstract class AtlasAction : WorkAction<AtlasParameters> {
        override fun execute() {
            val at = AccessTransformFormats.FML.read(parameters.atFile.path)
            // snapshot before visiting
            val expected = at.targets()
            val seen = ConcurrentHashMap.newKeySet<AtTarget>()

            Atlas().apply {
                install {
                    // Replace the inheritance provider to set ASM9 opcodes
                    val inheritanceProvider = AtlasTransformerContext::class.java.getDeclaredField("inheritanceProvider")
                    inheritanceProvider.isAccessible = true
                    val classProvider = ClassProviderInheritanceProvider::class.java.getDeclaredField("provider")
                    classProvider.isAccessible = true
                    inheritanceProvider.set(
                        it,
                        ClassProviderInheritanceProvider(
                            Opcodes.ASM9,
                            classProvider.get(inheritanceProvider.get(it)) as ClassProvider
                        )
                    )
                    // End replace inheritance provider

                    AtJarEntryTransformer(it, at, seen)
                }
                run(parameters.inputJar.path, parameters.outputJar.path)
            }
            val failures = (expected - seen)
                .map { "Access transformer targeting $it did not apply as its target doesn't exist" }
                .sorted()
            val logFile = parameters.logFile.path
            logFile.writeLines(failures)
            if (failures.isNotEmpty() && parameters.validateATs.get()) {
                throw GradleException("Applying class access transforms failed. Log file: $logFile")
            }
        }
    }

    interface AtlasParameters : WorkParameters {
        val inputJar: RegularFileProperty
        val atFile: RegularFileProperty
        val outputJar: RegularFileProperty
        val logFile: RegularFileProperty
        val validateATs: Property<Boolean>
    }
}

sealed interface AtTarget {
    data class Class(val name: String) : AtTarget {
        override fun toString() = "${name.replace('/', '.')} CLASS"
    }

    data class Field(val owner: String, val name: String) : AtTarget {
        override fun toString() = "${owner.replace('/', '.')} FIELD $name"
    }

    data class Method(val owner: String, val signature: MethodSignature) : AtTarget {
        override fun toString() = "${owner.replace('/', '.')} METHOD $signature"
    }
}

private fun AccessTransformSet.targets(): Set<AtTarget> = classes.flatMapTo(HashSet()) { (name, cls) ->
    buildList {
        add(AtTarget.Class(name))
        cls.fields.keys.mapTo(this) { AtTarget.Field(name, it) }
        cls.methods.keys.mapTo(this) { AtTarget.Method(name, it) }
    }
}

class AtJarEntryTransformer(
    private val context: AtlasTransformerContext,
    private val at: AccessTransformSet,
    private val seen: MutableSet<AtTarget>
) : JarEntryTransformer {
    override fun transform(entry: JarClassEntry): JarClassEntry {
        val reader = ClassReader(entry.contents)
        val writer = ClassWriter(reader, 0)
        reader.accept(AccessTransformerVisitor(at, context.inheritanceProvider(), writer, seen), 0)
        return JarClassEntry(entry.name, entry.time, writer.toByteArray())
    }
}

class AccessTransformerVisitor(
    private val at: AccessTransformSet,
    private val inheritanceProvider: InheritanceProvider,
    writer: ClassWriter,
    private val seen: MutableSet<AtTarget>
) : ClassVisitor(Opcodes.ASM9, writer) {

    private lateinit var className: String
    private lateinit var classTransform: AccessTransformSet.Class

    override fun visit(
        version: Int,
        access: Int,
        name: String,
        signature: String?,
        superName: String?,
        interfaces: Array<out String>?
    ) {
        className = name
        seen += AtTarget.Class(name)
        classTransform = completedClassAt(name)
        super.visit(version, classTransform.get().apply(access), name, signature, superName, interfaces)
    }

    override fun visitField(
        access: Int,
        name: String,
        descriptor: String,
        signature: String?,
        value: Any?
    ): FieldVisitor {
        seen += AtTarget.Field(className, name)
        return super.visitField(classTransform.getField(name).apply(access), name, descriptor, signature, value)
    }

    override fun visitMethod(
        access: Int,
        name: String,
        descriptor: String,
        signature: String?,
        exceptions: Array<out String>?
    ): MethodVisitor {
        val methodSignature = MethodSignature.of(name, descriptor)
        seen += AtTarget.Method(className, methodSignature)
        val newAccess = classTransform.getMethod(methodSignature).apply(access)
        return super.visitMethod(newAccess, name, descriptor, signature, exceptions)
    }

    override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
        super.visitInnerClass(name, outerName, innerName, completedClassAt(name).get().apply(access))
    }

    private fun completedClassAt(className: String): AccessTransformSet.Class = synchronized(at) {
        at.getOrCreateClass(className).apply { complete(inheritanceProvider) }
    }
}

fun AccessTransform?.apply(currentModifier: Int): Int {
    if (this == null) {
        return currentModifier
    }
    var value = currentModifier
    if (this.access != AccessChange.NONE) {
        value = value and AsmUtil.RESET_ACCESS
        value = value or this.access.modifier
    }
    when (this.final) {
        ModifierChange.REMOVE -> {
            value = value and Opcodes.ACC_FINAL.inv()
        }

        ModifierChange.ADD -> {
            value = value or Opcodes.ACC_FINAL
        }

        else -> {
        }
    }
    return value
}
