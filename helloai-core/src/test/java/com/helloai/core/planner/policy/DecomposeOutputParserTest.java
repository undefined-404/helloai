package com.helloai.core.planner.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecomposeOutputParserTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesLegacyBareArrayWithoutReviewFocus() throws Exception {
        String raw = """
                [
                  {"title":"t1","content":"c1","deliverable":"d1","acceptance":"a1"}
                ]
                """;
        DecomposeOutputParser.Parsed parsed = DecomposeOutputParser.parse(mapper, raw);
        assertEquals(1, parsed.items().size());
        assertEquals("t1", parsed.items().get(0).getTitle());
        assertFalse(parsed.objectForm());
        assertTrue(parsed.reviewFocus().isEmpty());
    }

    @Test
    void parsesObjectContractWithMarkdownFenceAndAlternateKeys() throws Exception {
        String raw = """
                ```json
                {
                  "drafts": [
                    {"title":"t1","content":"c1","deliverable":"d1","acceptance":"a1"},
                    {"title":"t2","content":"c2","deliverable":"d2","acceptance":"a2"}
                  ],
                  "reviewFocus": [
                    {"condition":"空输入","expectedBehavior":"给出必填提示","draftRef":2},
                    {"input":"并发提交","expected":"不产生重复任务","draftRef":"1"}
                  ]
                }
                ```
                """;
        DecomposeOutputParser.Parsed parsed = DecomposeOutputParser.parse(mapper, raw);
        assertEquals(2, parsed.items().size());
        assertTrue(parsed.objectForm());
        assertEquals(2, parsed.reviewFocus().size());
        assertEquals("空输入", parsed.reviewFocus().get(0).condition());
        assertEquals(2, parsed.reviewFocus().get(0).draftRef());
        assertEquals("并发提交", parsed.reviewFocus().get(1).condition());
    }

    @Test
    void reviewFocusIsCappedAndInvalidEntriesDropped() throws Exception {
        String raw = """
                {
                  "drafts":[{"title":"t1","content":"c1","deliverable":"d1","acceptance":"a1"}],
                  "reviewFocus":[
                    {"condition":"c1","expectedBehavior":"e1","draftRef":1},
                    {"condition":"c2","expectedBehavior":"e2","draftRef":1},
                    {"condition":"c3","expectedBehavior":"e3","draftRef":1},
                    {"condition":"c4","expectedBehavior":"e4","draftRef":1},
                    {"condition":"c5","expectedBehavior":"e5","draftRef":1},
                    {"condition":"c6","expectedBehavior":"e6","draftRef":1},
                    {"condition":"","expectedBehavior":"e7","draftRef":1},
                    {"condition":"c8","draftRef":1}
                  ]
                }
                """;
        DecomposeOutputParser.Parsed parsed = DecomposeOutputParser.parse(mapper, raw);
        assertEquals(DecomposeOutputParser.MAX_REVIEW_FOCUS, parsed.reviewFocus().size());
    }

    @Test
    void rejectsObjectWithoutDraftsArray() {
        String raw = """
                {"reviewFocus":[]}
                """;
        assertThrows(IllegalArgumentException.class, () -> DecomposeOutputParser.parse(mapper, raw));
    }

    @Test
    void rejectsEmptyOutput() {
        assertThrows(IllegalArgumentException.class, () -> DecomposeOutputParser.parse(mapper, "  "));
    }

    @Test
    void resolveDraftCodesMapsSeqAndDropsFilteredItems() {
        List<String> codes = Arrays.asList("202612020001", null, "202612020003");
        List<DecomposeOutputParser.ReviewFocusItem> focus = List.of(
                new DecomposeOutputParser.ReviewFocusItem("c1", "e1", 1),
                new DecomposeOutputParser.ReviewFocusItem("c2", "e2", 2),
                new DecomposeOutputParser.ReviewFocusItem("c3", "e3", "3"),
                new DecomposeOutputParser.ReviewFocusItem("c4", "e4", 9));
        List<Map<String, Object>> resolved = DecomposeOutputParser.resolveDraftCodes(focus, codes);
        assertEquals(2, resolved.size());
        assertEquals("202612020001", resolved.get(0).get("draftRef"));
        assertEquals("202612020003", resolved.get(1).get("draftRef"));
    }

    @Test
    void resolveDraftCodesAcceptsExplicitDraftCodeAndCapsAtFive() {
        List<String> codes = List.of("A", "B");
        List<DecomposeOutputParser.ReviewFocusItem> focus = List.of(
                new DecomposeOutputParser.ReviewFocusItem("c1", "e1", "A"),
                new DecomposeOutputParser.ReviewFocusItem("c2", "e2", 1),
                new DecomposeOutputParser.ReviewFocusItem("c3", "e3", 2),
                new DecomposeOutputParser.ReviewFocusItem("c4", "e4", 1),
                new DecomposeOutputParser.ReviewFocusItem("c5", "e5", 2),
                new DecomposeOutputParser.ReviewFocusItem("c6", "e6", 1));
        List<Map<String, Object>> resolved = DecomposeOutputParser.resolveDraftCodes(focus, codes);
        assertEquals(DecomposeOutputParser.MAX_REVIEW_FOCUS, resolved.size());
        assertEquals("A", resolved.get(0).get("draftRef"));
    }
}
