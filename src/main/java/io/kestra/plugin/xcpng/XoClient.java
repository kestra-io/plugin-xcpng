package io.kestra.plugin.xcpng;

import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.api.BackupArchivesApi;
import tech.vates.xenorchestra.client.api.TasksApi;
import tech.vates.xenorchestra.client.api.VmsApi;

// Per-run bundle of the SDK client and its API groups, all on one shared HttpClient that close() releases.
public final class XoClient implements AutoCloseable {
    private final XoApiClient apiClient;
    private final VmsApi vms;
    private final TasksApi tasks;
    private final BackupArchivesApi backupArchives;

    XoClient(XoApiClient apiClient) {
        this.apiClient = apiClient;
        this.vms = new VmsApi(apiClient);
        this.tasks = new TasksApi(apiClient);
        this.backupArchives = new BackupArchivesApi(apiClient);
    }

    public ApiClient apiClient() {
        return apiClient;
    }

    public VmsApi vms() {
        return vms;
    }

    public TasksApi tasks() {
        return tasks;
    }

    public BackupArchivesApi backupArchives() {
        return backupArchives;
    }

    @Override
    public void close() {
        apiClient.closeHttpClient();
    }
}
