package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedContentTreeSearchTest {
    @Test
    fun `search deduplicates document identities and terminates cycles`() {
        val root = Node("root", "root", directory = true)
        val left = Node("left", "left", directory = true)
        val right = Node("right", "right", directory = true)
        val hit = Node("same-uri", "match.txt", directory = false)
        val duplicateHandle = Node("same-uri", "match.txt", directory = false)
        root.children += listOf(left, right)
        left.children += listOf(hit, root)
        right.children += duplicateHandle

        val result = search(root, query = "match")

        assertEquals(listOf("same-uri"), result.matches.map { it.id })
        assertEquals(3, result.visited)
        assertFalse(result.truncated)
    }

    @Test
    fun `search truncates a deep tree at the configured depth`() {
        val root = Node("root", "root", directory = true)
        var parent = root
        repeat(100) { index ->
            val child = Node("node-$index", "node-$index", directory = true)
            parent.children += child
            parent = child
        }

        val result = search(root, query = "no-match", maxDepth = 8)

        assertEquals(8, result.visited)
        assertTrue(result.truncated)
    }

    @Test
    fun `search reports when the visit budget stops traversal`() {
        val root = Node("root", "root", directory = true)
        root.children += listOf(
            Node("first", "first.txt", directory = false),
            Node("second", "second.txt", directory = false),
        )

        val result = boundedContentTreeSearch(
            root = root,
            maxResults = 10,
            maxVisits = 1,
            maxDepth = 64,
            recursive = true,
            identity = { it.id },
            isDirectory = { it.directory },
            matches = { true },
            children = { it.children },
        )

        assertEquals(1, result.visited)
        assertEquals(1, result.matches.size)
        assertTrue(result.truncated)
    }

    @Test
    fun `search is complete when it finds exactly the result limit`() {
        val root = Node("root", "root", directory = true)
        root.children += listOf(
            Node("one", "hit-one.txt", directory = false),
            Node("two", "hit-two.txt", directory = false),
        )

        val result = search(root, query = "hit", maxResults = 2)

        assertEquals(2, result.matches.size)
        assertFalse(result.truncated)
    }

    @Test
    fun `search truncates only when an additional matching result exists`() {
        val root = Node("root", "root", directory = true)
        root.children += listOf(
            Node("one", "hit-one.txt", directory = false),
            Node("two", "hit-two.txt", directory = false),
            Node("three", "hit-three.txt", directory = false),
        )

        val result = search(root, query = "hit", maxResults = 2)

        assertEquals(2, result.matches.size)
        assertTrue(result.truncated)
    }

    @Test
    fun `depth boundary is complete when its immediate files cannot match`() {
        val root = Node("root", "root", directory = true)
        val boundary = Node("boundary", "boundary", directory = true)
        boundary.children += Node("unmatched", "other.txt", directory = false)
        root.children += boundary

        val result = search(root, query = "hit", maxDepth = 1)

        assertFalse(result.truncated)
    }

    @Test
    fun `shallow alias remains searchable after a deeper alias is encountered`() {
        val root = Node("root", "root", directory = true)
        val first = Node("first", "first", directory = true)
        val second = Node("second", "second", directory = true)
        val shared = Node("shared", "shared", directory = true)
        shared.children += Node("hit", "hit.txt", directory = false)
        first.children += second
        second.children += shared
        root.children += listOf(first, shared)

        val result = search(root, query = "hit", maxDepth = 3)

        assertEquals(listOf("hit"), result.matches.map { it.id })
    }

    private fun search(
        root: Node,
        query: String,
        maxResults: Int = 20,
        maxDepth: Int = 64,
    ) = boundedContentTreeSearch(
        root = root,
        maxResults = maxResults,
        maxVisits = 10_000,
        maxDepth = maxDepth,
        recursive = true,
        identity = { it.id },
        isDirectory = { it.directory },
        matches = { it.name.contains(query, ignoreCase = true) },
        children = { it.children },
    )

    private class Node(
        val id: String,
        val name: String,
        val directory: Boolean,
        val children: MutableList<Node> = mutableListOf(),
    )
}
