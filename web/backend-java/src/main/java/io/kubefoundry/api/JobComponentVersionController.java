package io.kubefoundry.api;

import io.kubefoundry.installer.JobComponentVersionService;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/jobs")
public class JobComponentVersionController {
    private final JobComponentVersionService versions;
    public JobComponentVersionController(JobComponentVersionService versions) { this.versions = versions; }
    @GetMapping("/{jobId}/component-versions")
    public JobComponentVersionService.Report report(@PathVariable long jobId) { return versions.report(jobId); }
}
