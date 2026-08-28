package com.zl.ai.gladosclaw.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AttachmentPolicyTest {

    @Test
    void acceptsSupportedImagesAndOfficeDocuments() {
        for (String extension : new String[]{"jpg", "png", "gif", "webp", "txt", "pdf",
                "doc", "docx", "xls", "xlsx", "ppt", "pptx"}) {
            assertTrue(AttachmentPolicy.isAllowedExtension("uploads/file." + extension), extension);
        }
        assertFalse(AttachmentPolicy.isAllowedExtension("uploads/file.svg"));
        assertFalse(AttachmentPolicy.isAllowedExtension("uploads/file.exe"));
    }

    @Test
    void acceptsDeclaredOfficeMimeTypesButRejectsSvgAndUnknownTypes() {
        assertTrue(AttachmentPolicy.isAllowedMimeType(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        assertTrue(AttachmentPolicy.isAllowedMimeType("application/vnd.ms-powerpoint"));
        assertFalse(AttachmentPolicy.isAllowedMimeType("image/svg+xml"));
        assertFalse(AttachmentPolicy.isAllowedMimeType("application/octet-stream"));
    }
}
