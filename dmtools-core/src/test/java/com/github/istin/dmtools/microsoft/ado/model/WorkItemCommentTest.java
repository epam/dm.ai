// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2024 EPAM Systems, Inc.

package com.github.istin.dmtools.microsoft.ado.model;

import com.github.istin.dmtools.common.model.ToText;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class WorkItemCommentTest {

    @Test
    void toText_includesAuthorCreatedAndBody() throws IOException {
        WorkItemComment comment = new WorkItemComment(
                "{\"id\":101,\"text\":\"Please fix AC #2\",\"createdDate\":\"2026-04-01T10:15:30Z\","
                        + "\"createdBy\":{\"id\":\"u1\",\"displayName\":\"Jane Doe\",\"uniqueName\":\"jane@example.com\"}}");

        assertInstanceOf(ToText.class, comment);
        String text = comment.toText();
        assertTrue(text.contains("author: Jane Doe jane@example.com"));
        assertTrue(text.contains("Created:2026-04-01T10:15:30Z"));
        assertTrue(text.contains("Please fix AC #2"));
    }

    @Test
    void toText_handlesMissingAuthorAndDate() throws IOException {
        WorkItemComment comment = new WorkItemComment("{\"id\":102,\"text\":\"Body only\"}");

        String text = comment.toText();
        assertFalse(text.contains("author:"));
        assertFalse(text.contains("Created:"));
        assertTrue(text.contains("Body only"));
    }
}
