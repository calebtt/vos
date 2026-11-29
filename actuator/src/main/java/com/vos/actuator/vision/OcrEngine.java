package com.vos.actuator.vision;

import com.vos.actuator.ui.ScreenSnapshot;
import com.vos.actuator.ui.UiRect;
import java.util.List;
import java.util.Objects;

/**
 * Pure-Java seam for on-device OCR used by {@link TreeTrustChecker} (decision 38, §3.12,
 * M3-TREE-01 #102). Never backed by cloud/network OCR, and never invoked on {@code FLAG_SECURE}
 * screens.
 */
public interface OcrEngine {
    /** One OCR-detected text box in display-frame coordinates. */
    record OcrBox(String text, UiRect bounds) {
        public OcrBox {
            text = text == null ? "" : text;
            bounds = Objects.requireNonNull(bounds, "bounds");
        }
    }

    /** Result of running on-device OCR over a non-secure screenshot. */
    record OcrResult(List<OcrBox> boxes) {
        public OcrResult {
            boxes = boxes == null ? List.of() : List.copyOf(boxes);
        }
    }

    /** Runs on-device OCR for {@code snapshot}. Must never be called on secure windows. */
    OcrResult recognize(ScreenSnapshot snapshot);
}
