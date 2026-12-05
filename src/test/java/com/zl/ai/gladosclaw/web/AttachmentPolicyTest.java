package com.zl.ai.gladosclaw.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AttachmentPolicyTest {

    @Test
    void acceptsSupportedImagesAndOfficeDocuments() {
        for (String extension : new String[]{"jpg", "png", "gif", "webp", "txt", "md", "markdown", "pdf",
                "doc", "docx", "xls", "xlsx", "ppt", "pptx"}) {
            assertTrue(AttachmentPolicy.isAllowedExtension("uploads/file." + extension), extension);
        }
        assertFalse(AttachmentPolicy.isAllowedExtension("uploads/file.svg"));
        assertFalse(AttachmentPolicy.isAllowedExtension("uploads/file.exe"));
        assertTrue(AttachmentPolicy.isDocumentExtension("notes.md"));
    }

    @Test
    void acceptsDeclaredOfficeMimeTypesButRejectsSvgAndUnknownTypes() {
        assertTrue(AttachmentPolicy.isAllowedMimeType(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        assertTrue(AttachmentPolicy.isAllowedMimeType("application/vnd.ms-powerpoint"));
        assertTrue(AttachmentPolicy.isAllowedMimeType("text/markdown"));
        assertTrue(AttachmentPolicy.isAllowedMimeType("text/x-markdown"));
        assertTrue(AttachmentPolicy.extensionForMime("text/markdown").equals(".md"));
        assertFalse(AttachmentPolicy.isAllowedMimeType("image/svg+xml"));
        assertFalse(AttachmentPolicy.isAllowedMimeType("application/octet-stream"));
    }
}
