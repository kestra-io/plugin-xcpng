package io.kestra.plugin.xcpng;

import tech.vates.xenorchestra.client.ApiClient;
import tech.vates.xenorchestra.client.api.BackupArchivesApi;
import tech.vates.xenorchestra.client.api.BackupJobsApi;
import tech.vates.xenorchestra.client.api.TasksApi;
import tech.vates.xenorchestra.client.api.VmsApi;

/**
 * Per-run bundle of the SDK client and the API groups the plugin uses. The SDK builds a fresh
 * {@code HttpClient} for every request, so there is nothing to close.
 */
public final class XoClient {
    private final ApiClient apiClient;
    private final VmsApi vms;
    private final TasksApi tasks;
    private final BackupJobsApi backupJobs;
    private final BackupArchivesApi backupArchives;

    XoClient(ApiClient apiClient) {
        this.apiClient = apiClient;
        this.vms = new VmsApi(apiClient);
        this.tasks = new TasksApi(apiClient);
        this.backupJobs = new BackupJobsApi(apiClient);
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

    public BackupJobsApi backupJobs() {
        return backupJobs;
    }

    public BackupArchivesApi backupArchives() {
        return backupArchives;
    }
}
