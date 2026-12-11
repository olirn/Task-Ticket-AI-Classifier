package org.laa.classify

import tools.jackson.databind.json.JsonMapper

/**
 * Evaluates the prompt against the labelled synthetic tickets in src/test/resources/eval/tickets.jsonl
 * using the same OllamaClient as the service (without starting Spring). Needs a running local Ollama.
 *
 *   mvn -q test-compile exec:java
 */
fun main() {
    val mapper = JsonMapper.builder().build()
    val tickets = (object {}.javaClass.getResourceAsStream("/eval/tickets.jsonl") ?: error("Missing eval set"))
        .bufferedReader().readLines().filter { it.isNotBlank() }.map { line ->
            val node = mapper.readTree(line)
            Triple(node["id"].asString(), Topic.fromWire(node["topic"].asString())!!, node["text"].asString())
        }

    // Same defaults and env overrides as application.properties.
    val client = OllamaClient(
        baseUrl = System.getenv("OLLAMA_URL") ?: "http://127.0.0.1:11434",
        model = System.getenv("OLLAMA_MODEL") ?: "qwen2.5:1.5b",
        timeoutSeconds = System.getenv("OLLAMA_TIMEOUT_SECONDS")?.toLong() ?: 60,
    )
    val overlap = tickets.filter { client.systemPrompt.contains(it.third, ignoreCase = true) }
    require(overlap.isEmpty()) { "Eval tickets also appear in prompt examples: ${overlap.map { it.first }}" }

    val results = tickets.map { (id, expected, text) ->
        val predicted = try {
            client.classify(text)
        } catch (e: ModelException) {
            println("$id: model error HTTP ${e.httpStatus}: ${e.message}")
            null
        }
        Triple(id, expected, predicted)
    }

    println()
    println("%-16s %9s %7s %6s %8s".format("topic", "precision", "recall", "f1", "support"))
    for (topic in Topic.entries) {
        val tp = results.count { it.second == topic && it.third == topic }
        val predictedCount = results.count { it.third == topic }
        val support = results.count { it.second == topic }
        val p = if (predictedCount == 0) 0.0 else tp.toDouble() / predictedCount
        val r = if (support == 0) 0.0 else tp.toDouble() / support
        val f1 = if (p + r == 0.0) 0.0 else 2 * p * r / (p + r)
        println("%-16s %9.2f %7.2f %6.2f %8d".format(topic.wire, p, r, f1, support))
    }
    val correct = results.count { it.second == it.third }
    println("\naccuracy: $correct/${results.size}, model errors: ${results.count { it.third == null }}")

    println("\nconfusion (rows = expected, cols = predicted):")
    val cols = Topic.entries.map { it.wire.take(14) } + "error"
    println("%-16s".format("") + cols.joinToString("") { "%15s".format(it) })
    for (expected in Topic.entries) {
        val row = Topic.entries.map { p -> results.count { it.second == expected && it.third == p } } +
            results.count { it.second == expected && it.third == null }
        println("%-16s".format(expected.wire) + row.joinToString("") { "%15d".format(it) })
    }

    val misses = results.filter { it.second != it.third }
    if (misses.isNotEmpty()) {
        println("\nmisclassified:")
        misses.forEach { println("  ${it.first}: expected ${it.second.wire}, got ${it.third?.wire ?: "error"}") }
    }
}
