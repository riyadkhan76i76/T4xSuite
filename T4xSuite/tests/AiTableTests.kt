package dev.t4xsuite.contracts.aitable

class TableContract {

// @production AiTableTests_1

    fun parse(text: String, streaming: Boolean = false) = markdownTables(text.split('\n'), streaming).map { it.rows }
    fun ranges(text: String) = markdownTables(text.split('\n'), false).map { it.startLine to it.endLine }
    fun cells(text: String) = tableCells(text)
}
fun runTests() {
    val renderer = TableContract()
    var checks = 0
    fun expect(value: Boolean) { check(value) { "Table check ${checks + 1}" }; checks++ }
    val header = listOf("Name", "Value")
    val row = listOf("**bold**", "`payload`")
    val table = "| Name | Value |\n| :-- | --: |\n| **bold** | `payload` |"
    expect(renderer.parse(table) == listOf(listOf(header, row)))
    expect(renderer.parse(table, true).isEmpty())
    expect(renderer.parse(table + "\n", true) == listOf(listOf(header, row)))
    expect(renderer.parse("Name | Value\n-- | --\na | b").single() == listOf(header, listOf("a", "b")))
    expect(renderer.parse(" Name | Value \r\n :---: | ---: \r\n 😀 | αβ \r\n").single()[1] == listOf("😀", "αβ"))
    expect(renderer.cells("| a || c |") == listOf("a", "", "c"))
    expect(renderer.cells("  a | b  ") == listOf("a", "b"))
    expect(renderer.cells("| |") == listOf(""))
    expect(renderer.parse(table + "\n| short |").single().last() == listOf("short"))
    expect(renderer.parse(table + "\n| a | b | c |").single().last() == listOf("a", "b", "c"))
    expect(renderer.parse(table + "\n| new | partial", true).single().size == 2)
    expect(renderer.parse(table + "\n| new | complete |\n", true).single().size == 3)
    for (invalid in listOf("", "a | b", "a | b\n-- | --", "a | b\n-- | --\n",
        "a | b\n- | --\na | b", "a | b\n-- | nope\na | b", "a | b\n--\na | b",
        "a | b\n-- | --\nno pipes", "a | b\n\n-- | --\na | b")) {
        expect(renderer.parse(invalid).isEmpty())
    }
    expect(renderer.parse("```md\n$table").isEmpty())
    expect(renderer.parse("```md\n$table\n```").isEmpty())
    expect(renderer.parse("```md\n$table\n```\n$table").size == 1)
    expect(renderer.parse("```md\n$table\n```").isEmpty())
    expect(renderer.parse("a | b\n-- | --\n``` | not a row").isEmpty())
    expect(renderer.parse("Before\n$table\nAfter").single() == listOf(header, row))
    expect(renderer.ranges("Before\n$table\nAfter") == listOf(1 to 4))
    expect(renderer.parse("$table\n\n$table").size == 2)
    expect(renderer.parse("$table\n\n$table", true).size == 1)
    val streaming = table + "\n| next | value |\n"
    val firstComplete = table.length + 1
    for (length in 0..streaming.length) {
        val parsed = renderer.parse(streaming.take(length), true)
        expect(parsed.isNotEmpty() == (length >= firstComplete))
        if (parsed.isNotEmpty()) expect(parsed.single().size == if (length == streaming.length) 3 else 2)
    }
    println("PASS AI tables: $checks parser/streaming checks")
}
