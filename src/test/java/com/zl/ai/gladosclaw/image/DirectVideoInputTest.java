package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DirectVideoInputTest {
    @Test void sourceVideoIsPersistedWithOwnerAndRestoredFromHistory(@TempDir Path workspace) throws Exception {
        var owners = new java.util.HashMap<String, String>();
        var store = new GeneratedVideoStore(workspace.toString(), (path, owner, name) -> owners.put(path, owner));
        byte[] bytes = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        var request = new VideoGenerationRequest("视频编辑");
        request.setMedia(List.of(VideoGenerationRequest.VideoMedia.image(VideoGenerationRequest.MediaKind.VIDEO,
                "video/mp4", Base64.getEncoder().encodeToString(bytes))));
        try (var sessions = new SessionManager(workspace.toString())) {
            new DirectVideoModeService(null, store, sessions).prepareRequest("web:main", "local:default", request);
        }
        try (var sessions = new SessionManager(workspace.toString())) {
            var message = sessions.getOrCreate("web:main").getMessages().get(0);
            String ref = message.getVideos().get(0);
            assertEquals("local:default", owners.get(ref));
            assertArrayEquals(bytes, Files.readAllBytes(workspace.resolve(ref)));
        }
    }
}
