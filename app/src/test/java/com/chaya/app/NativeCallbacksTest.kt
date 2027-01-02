package com.chaya.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Native code finds Kotlin by name, and release builds are shrunk by R8, which renames whatever its rules don't keep: a
 * progress callback was renamed once, and "Make subtitles" closed the app on the first phone it ran on while every test
 * passed (tests and debug builds are not shrunk). Reading the C sources and the rules is what catches it before a phone
 * does.
 */
class NativeCallbacksTest {
    private val sources = File("src/main/cpp").walkTopDown().filter { it.isFile && it.extension in setOf("c", "cpp") }.toList()
    private val rules = File("proguard-rules.pro").readText()

    @Test
    fun `every method the native code looks up by name is kept from R8`() {
        assertTrue("No native sources found from ${File(".").absolutePath}", sources.isNotEmpty())
        val looked = sources.flatMap { file ->
            Regex("""Get(?:Static)?MethodID\([^"]*"([A-Za-z_][A-Za-z0-9_]*)"""").findAll(file.readText()).map { it.groupValues[1] }.toList()
        }
        val unkept = looked.filter { name -> !Regex("""\b$name\s*\(""").containsMatchIn(rules) }
        assertTrue("Methods the native code calls by name that R8 may rename: $unkept", unkept.isEmpty())
    }

    @Test
    fun `every class with functions in the native code keeps its name, which those are found by`() {
        val bridged = sources.flatMap { Regex("""Java_com_chaya_app_speech_([A-Za-z]+)_""").findAll(it.readText()).map { found -> found.groupValues[1] } }.toSet()
        assertTrue("transcribe.cpp's and TinyASR's bridges are found: $bridged", bridged.containsAll(setOf("Transcriber", "TinyAsr")))
        val unkept = bridged.filter { "-keepclasseswithmembernames class com.chaya.app.speech.$it {" !in rules }
        assertTrue("Classes R8 may rename: $unkept", unkept.isEmpty())
    }
}
