package com.wodcapture.domain.catalog

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Benchmark(
    val id: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val category: String,
    val format: String,
    val scheme: String,
    val rx: String,
    val score: String,
)

@Serializable
private data class BenchmarkFile(val schemaVersion: Int, val kind: String, val items: List<Benchmark>)

object BenchmarkCatalog {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): List<Benchmark> {
        val file = json.decodeFromString(BenchmarkFile.serializer(), text)
        require(file.schemaVersion == 1 && file.kind == "benchmarks") { "Unsupported benchmark catalog" }
        return file.items
    }

    fun fromClasspath(resource: String = "/benchmarks.json"): List<Benchmark> {
        val text = BenchmarkCatalog::class.java.getResourceAsStream(resource)
            ?.bufferedReader()?.use { it.readText() }
            ?: error("Benchmark catalog resource $resource missing")
        return parse(text)
    }
}
