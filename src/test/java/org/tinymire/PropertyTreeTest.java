package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.List;
import org.junit.Test;

public class PropertyTreeTest {
    @Test
    public void matchesDirectoryLevelsAndRecursiveTrees() throws Exception {
        PropertyTree tree = new PropertyTree();
        tree.add("/alpha", new PropertyTree.Value("STRING", "root"));
        tree.add("/alpha/child", new PropertyTree.Value("STRING", "child"));
        tree.add("/alpha/deep/leaf", new PropertyTree.Value("STRING", "leaf"));
        tree.add("/beta/child", new PropertyTree.Value("STRING", "other"));

        assertEquals(List.of("/alpha", "/beta"), paths(tree, "/"));
        assertEquals(List.of("/alpha", "/beta"), paths(tree, "*"));
        assertEquals(List.of("/alpha"), paths(tree, "ALP*"));
        assertEquals(List.of("/alpha/child", "/alpha/deep"), paths(tree, "/alpha/"));
        assertEquals(List.of("/alpha/child", "/alpha/deep", "/alpha/deep/leaf"),
                paths(tree, "/alpha/**"));
        assertEquals(List.of("/alpha", "/alpha/child", "/alpha/deep", "/alpha/deep/leaf",
                "/beta", "/beta/child"), paths(tree, "/**"));
        assertEquals(List.of("/alpha/child", "/beta/child"), paths(tree, "*/child"));
        assertEquals(List.of(), paths(tree, "/missing/**"));
    }

    @Test
    public void matchesLegacySegmentWildcardsAndReportsInvalidPatterns() throws Exception {
        PropertyTree tree = new PropertyTree();
        tree.add("/a1", new PropertyTree.Value("STRING", ""));
        tree.add("/b2", new PropertyTree.Value("STRING", ""));
        tree.add("/c3", new PropertyTree.Value("STRING", ""));
        tree.add("/star*", new PropertyTree.Value("STRING", ""));
        tree.add("/red fox", new PropertyTree.Value("STRING", ""));
        tree.add("/blue fox", new PropertyTree.Value("STRING", ""));
        assertEquals(List.of("/a1", "/b2"), paths(tree, "[a-b]?"));
        assertEquals(List.of("/c3"), paths(tree, "[^a-b]?"));
        assertEquals(List.of("/star*"), paths(tree, "star\\*"));
        assertEquals(List.of("/blue fox", "/red fox"), paths(tree, "{red|blue} fox"));
        assertEquals(List.of("/blue fox"), paths(tree, "{^red} fox"));
        for (String pattern : List.of("[a-b]?", "[^a-b]?", "star\\*", "{red|blue} fox", "{^red} fox", "/**")) {
            assertEquals(tree.matchCanonical(pattern), tree.matchCanonical(pattern, 100000, 100));
        }
        assertThrows(IllegalArgumentException.class, () -> tree.match("[abc"));
        assertThrows(IllegalArgumentException.class, () -> tree.match("missing/[abc"));
        assertThrows(IllegalArgumentException.class, () -> tree.match("foo\\"));
    }

    @Test
    public void mergesCaseVariantsOfTheSameDirectory() throws Exception {
        PropertyTree tree = new PropertyTree();
        tree.add("/Mixed/one", new PropertyTree.Value("STRING", "first"));
        tree.add("/mixed/two", new PropertyTree.Value("STRING", "second"));
        assertEquals(List.of("/Mixed"), paths(tree, "/"));
        assertEquals(List.of("/Mixed/one", "/Mixed/two"), paths(tree, "/MIXED/"));
    }

    @Test
    public void usesDatabaseCanonicalKeysRatherThanJavaCaseEquivalence() throws Exception {
        PropertyTree tree = new PropertyTree();
        tree.add("/I/a", "/i/a", new PropertyTree.Value("STRING", "first"));
        tree.add("/\u0131/a", "/\u0131/a", new PropertyTree.Value("STRING", "second"));
        assertEquals(2, tree.matchCanonical("/").size());
        assertEquals(List.of("/I/a"), tree.matchCanonical("/i/a").stream()
                .map(PropertyTree.Entry::path).toList());
    }

    @Test
    public void listsLiteralDirectoriesAndBoundsWildcardWorkAndResults() throws Exception {
        PropertyTree tree = new PropertyTree();
        tree.add("/literal[*]/Alpha", new PropertyTree.Value("STRING", ""));
        tree.add("/literal[*]/branch/leaf", new PropertyTree.Value("STRING", ""));
        assertEquals(List.of("/literal[*]/Alpha", "/literal[*]/branch"),
                tree.listCanonical("/literal[*]", "*", 10000, 10).stream()
                        .map(PropertyTree.Entry::path).toList());
        assertEquals(List.of("/literal[*]/Alpha"),
                tree.listCanonical("/literal[*]", "a*", 10000, 10).stream()
                        .map(PropertyTree.Entry::path).toList());
        assertThrows(IllegalArgumentException.class, () -> tree.listCanonical("/absent", "[", 10000, 10));
        assertThrows(PropertyTree.LimitException.class, () -> tree.matchCanonical("/**", 10000, 1));
        assertThrows(PropertyTree.LimitException.class, () -> tree.matchCanonical("/*a*a*a*b", 3, 10));
        tree.add("/" + "a".repeat(80), new PropertyTree.Value("STRING", ""));
        assertThrows(PropertyTree.LimitException.class,
                () -> tree.matchCanonical("/" + "a*".repeat(40) + "b", 1000, 10));
    }

    private static List<String> paths(PropertyTree tree, String pattern) {
        return tree.match(pattern).stream().map(PropertyTree.Entry::path).toList();
    }
}
