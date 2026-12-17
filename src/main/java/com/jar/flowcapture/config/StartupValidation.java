package com.jar.flowcapture.config;

import com.jar.flowcapture.settings.OutputPathService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Says at boot when the FE repo is missing. The studio starts anyway, because the repo is chosen
 * on its Setup page; RepoGate blocks everything else until then.
 */
@Slf4j
@Component
public class StartupValidation implements ApplicationRunner {

    private final OutputPathService outputPath;

    public StartupValidation(OutputPathService outputPath) {
        this.outputPath = outputPath;
    }

    @Override
    public void run(ApplicationArguments args) {
        String problem = outputPath.repoProblem();
        if (problem != null) log.warn("{} http://localhost:8787/setup", problem);
    }
}
