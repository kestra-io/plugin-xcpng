package io.kestra.plugin.xcpng;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.models.validations.ModelValidator;
import io.kestra.plugin.xcpng.snapshot.CreateVmSnapshot;
import io.kestra.plugin.xcpng.snapshot.DeleteVmSnapshot;
import io.kestra.plugin.xcpng.snapshot.ListVmSnapshots;
import io.kestra.plugin.xcpng.snapshot.RevertVmSnapshot;
import io.kestra.plugin.xcpng.task.AbortTask;
import io.kestra.plugin.xcpng.task.WaitForTask;
import io.kestra.plugin.xcpng.template.DeleteTemplate;
import io.kestra.plugin.xcpng.template.ListTemplates;
import io.kestra.plugin.xcpng.vm.*;
import io.kestra.plugin.xcpng.vm.Trigger;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * Flow validation runs the Jakarta constraints on every task: a constraint without a validator for
 * {@code Property<T>} makes saving a flow fail with a 500, which only a validator run catches.
 */
@KestraTest
class XoTasksValidationTest {
    @Inject
    private ModelValidator modelValidator;

    private static Property<String> s(String value) {
        return Property.ofValue(value);
    }

    @Test
    void every_task_passes_model_validation() {
        var url = s("https://xo.example.org");
        var token = s("t");
        var tasks = List.<Task>of(
            ListVms.builder().id("a").type(ListVms.class.getName()).url(url).token(token).limit(Property.ofValue(10)).build(),
            ListTemplates.builder().id("a").type(ListTemplates.class.getName()).url(url).token(token).limit(Property.ofValue(10)).build(),
            ListVmSnapshots.builder().id("a").type(ListVmSnapshots.class.getName()).url(url).token(token).limit(Property.ofValue(10)).build(),
            GetVm.builder().id("a").type(GetVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            CreateVm.builder().id("a").type(CreateVm.class.getName()).url(url).token(token).poolId(s("p")).template(s("t")).build(),
            CloneVm.builder().id("a").type(CloneVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            UpdateVm.builder().id("a").type(UpdateVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            DeleteVm.builder().id("a").type(DeleteVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            StartVm.builder().id("a").type(StartVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            StopVm.builder().id("a").type(StopVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            RebootVm.builder().id("a").type(RebootVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            SuspendVm.builder().id("a").type(SuspendVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            ResumeVm.builder().id("a").type(ResumeVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            PauseVm.builder().id("a").type(PauseVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            UnpauseVm.builder().id("a").type(UnpauseVm.class.getName()).url(url).token(token).vmId(s("v")).build(),
            MigrateVm.builder().id("a").type(MigrateVm.class.getName()).url(url).token(token).vmId(s("v")).hostId(s("h")).build(),
            CreateVmSnapshot.builder().id("a").type(CreateVmSnapshot.class.getName()).url(url).token(token).vmId(s("v")).build(),
            DeleteVmSnapshot.builder().id("a").type(DeleteVmSnapshot.class.getName()).url(url).token(token).snapshotId(s("s")).build(),
            RevertVmSnapshot.builder().id("a").type(RevertVmSnapshot.class.getName()).url(url).token(token).vmId(s("v")).snapshotId(s("s")).build(),
            DeleteTemplate.builder().id("a").type(DeleteTemplate.class.getName()).url(url).token(token).templateId(s("t")).build(),
            WaitForTask.builder().id("a").type(WaitForTask.class.getName()).url(url).token(token).taskId(s("t")).build(),
            AbortTask.builder().id("a").type(AbortTask.class.getName()).url(url).token(token).taskId(s("t")).build()
        );

        for (var task : tasks) {
            assertThat(task.getClass().getSimpleName(), modelValidator.isValid(task).isEmpty(), is(true));
        }
    }

    @Test
    void the_vm_trigger_requires_a_url_like_the_tasks() {
        var trigger = Trigger.builder().id("a").type(Trigger.class.getName()).token(s("t"));

        assertThat(modelValidator.isValid(trigger.build()).isPresent(), is(true));
        assertThat(modelValidator.isValid(trigger.url(s("https://xo.example.org")).build()).isEmpty(), is(true));
    }
}
