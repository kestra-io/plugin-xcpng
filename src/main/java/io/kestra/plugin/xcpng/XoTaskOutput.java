package io.kestra.plugin.xcpng;

import io.kestra.core.models.tasks.Output;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@Getter
public class XoTaskOutput implements Output {
    @Schema(
        title = "XO task id",
        description = "Id of the Xen Orchestra task. Pass it to `io.kestra.plugin.xcpng.task.WaitForTask` to wait for it later."
    )
    private final String taskId;

    @Schema(
        title = "XO task status",
        description = "One of `pending`, `success`, `failure` or `interrupted`. It is `pending` when `waitForCompletion` is `false`."
    )
    private final String status;
}
