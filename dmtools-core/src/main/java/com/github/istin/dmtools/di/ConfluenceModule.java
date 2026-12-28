// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2024 EPAM Systems, Inc.

package com.github.istin.dmtools.di;

import com.github.istin.dmtools.atlassian.confluence.BasicConfluence;
import com.github.istin.dmtools.atlassian.confluence.Confluence;
import com.github.istin.dmtools.common.kb.KnowledgeBaseConfig;
import com.github.istin.dmtools.common.model.ITicket;
import com.github.istin.dmtools.common.tracker.TrackerClient;
import com.github.istin.dmtools.context.UriToObjectFactory;
import dagger.Module;
import dagger.Provides;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.inject.Singleton;
import java.io.IOException;

@Module
public class ConfluenceModule {

    private static final Logger logger = LogManager.getLogger(ConfluenceModule.class);

    @Provides
    @Singleton
    Confluence provideConfluence() {
        BasicConfluence confluence;
        try {
            confluence = BasicConfluence.getInstance();
        } catch (IOException e) {
            throw new RuntimeException("Failed to create Confluence instance", e);
        }
        if (confluence == null) {
            // epam/dm.ai#912: getInstance() returns null when Confluence is not configured
            // (strict contract for direct callers). The Dagger graph requires a non-null
            // binding, so - exactly like JiraModule does for Jira - inject a lazy-failing
            // client: it is only touched when Confluence tools are actually invoked.
            logger.warn("Confluence is not fully configured; injecting a lazy-failing client. Set CONFLUENCE_BASE_PATH and CONFLUENCE_EMAIL+CONFLUENCE_API_TOKEN (or CONFLUENCE_LOGIN_PASS_TOKEN) to configure it.");
            KnowledgeBaseConfig config = BasicConfluence.CONFIG;
            try {
                confluence = new BasicConfluence(config.getPath(), config.getAuth(), config.getWorkspace());
                if (config.getApiVersion() != null) {
                    confluence.setApiVersion(config.getApiVersion());
                }
                if (BasicConfluence.AUTH_TYPE != null) {
                    confluence.setAuthType(BasicConfluence.AUTH_TYPE);
                }
            } catch (IOException e) {
                throw new RuntimeException("Failed to create Confluence instance", e);
            }
        }
        return confluence;
    }

    @Provides
    UriToObjectFactory provideUriToObjectFactory(TrackerClient<? extends ITicket> trackerClient, 
                                                 Confluence confluence, 
                                                 SourceCodeFactory sourceCodeFactory) {
        logger.debug("[ConfluenceModule] Creating UriToObjectFactory for standalone mode");
        return new UriToObjectFactory(trackerClient, confluence, sourceCodeFactory);
    }
}