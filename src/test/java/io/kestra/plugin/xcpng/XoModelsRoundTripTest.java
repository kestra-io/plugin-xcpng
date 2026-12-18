package io.kestra.plugin.xcpng;

import org.junit.jupiter.api.Test;
import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.model.CreateActionReturnTypeVoid;
import tech.vates.xenorchestra.client.model.UnbrandCreateVmBody;
import tech.vates.xenorchestra.client.model.UnbrandXoTask;
import tech.vates.xenorchestra.client.model.UnbrandXoVm;
import tech.vates.xenorchestra.client.model.UpdateVmRequestBody;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * The SDK is compiled against Jackson 2.21 and runs on the Jackson pinned by the Kestra platform:
 * each model the plugin exchanges with XO must survive a round trip on that version.
 */
class XoModelsRoundTripTest {
    private final ApiClient client = new ApiClient();

    @Test
    void task() throws Exception {
        var task = client.getObjectMapper().readValue(
            "{\"id\":\"t1\",\"status\":\"failure\",\"start\":1.5,\"end\":2,\"result\":{\"message\":\"boom\"},\"unknown\":true}", UnbrandXoTask.class
        );

        assertThat(task.getStatus(), is(UnbrandXoTask.StatusEnum.FAILURE));
        assertThat(task.getResult().get("message"), is("boom"));
    }

    @Test
    void action_return() throws Exception {
        assertThat(client.getObjectMapper().readValue("{\"taskId\":\"t1\"}", CreateActionReturnTypeVoid.class).getTaskId(), is("t1"));
    }

    @Test
    void vm() throws Exception {
        var vm = client.getObjectMapper().readValue(
            "{\"id\":\"vm-1\",\"name_label\":\"web\",\"power_state\":\"Running\",\"addresses\":{\"0/ipv4/0\":\"10.0.0.5\"},\"tags\":[\"a\"]}", UnbrandXoVm.class
        );

        assertThat(vm.getNameLabel(), is("web"));
        assertThat(((java.util.Map<?, ?>) vm.getAddresses()).get("0/ipv4/0"), is("10.0.0.5"));
    }

    @Test
    void create_vm_body_serialises_with_xo_field_names() throws Exception {
        var json = client.getObjectMapper().writeValueAsString(new UnbrandCreateVmBody().template("tpl").nameLabel("n").cloudConfig("c"));

        assertThat(json, is("{\"cloud_config\":\"c\",\"name_label\":\"n\",\"template\":\"tpl\"}"));
    }

    @Test
    void update_vm_body_round_trips() throws Exception {
        var body = client.getObjectMapper().readValue("{\"nameLabel\":\"n\",\"notes\":null}", UpdateVmRequestBody.class);

        assertThat(body.getNameLabel(), is("n"));
    }
}
