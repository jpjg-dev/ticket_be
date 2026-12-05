package com.jipi.ticket_ledger.featureflag.presentation;

import com.jipi.ticket_ledger.featureflag.application.FeatureFlagService;
import com.jipi.ticket_ledger.featureflag.domain.QueueModeSnapshot;
import com.jipi.ticket_ledger.featureflag.presentation.dto.QueueModeResponse;
import com.jipi.ticket_ledger.featureflag.presentation.dto.UpdateQueueModeRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Admin Feature Flag API", description = "관리자용 큐 롤아웃 기능 플래그 API")
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/feature-flags")
public class AdminFeatureFlagController {

    private final FeatureFlagService featureFlagService;

    @Operation(summary = "현재 큐 모드 조회")
    @GetMapping
    public QueueModeResponse getFeatureFlags() {
        return toResponse(featureFlagService.getCurrentQueueMode());
    }

    @Operation(summary = "큐 모드 변경")
    @PutMapping("/queue-mode")
    public QueueModeResponse updateQueueMode(@Valid @RequestBody UpdateQueueModeRequest request) {
        return toResponse(featureFlagService.updateQueueMode(request.mode(), request.expectedVersion()));
    }

    private QueueModeResponse toResponse(QueueModeSnapshot snapshot) {
        // 자동 활성화가 없으므로(#97) 실효 모드 = 설정 모드. 응답 필드는 FE 호환을 위해 유지한다.
        return QueueModeResponse.from(snapshot, snapshot.queueMode(), false);
    }
}
