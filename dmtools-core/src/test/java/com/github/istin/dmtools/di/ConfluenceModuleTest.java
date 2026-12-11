// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2024 EPAM Systems, Inc.

package com.github.istin.dmtools.di;

import com.github.istin.dmtools.atlassian.confluence.BasicConfluence;
import com.github.istin.dmtools.atlassian.confluence.Confluence;
import com.github.istin.dmtools.common.kb.KnowledgeBaseConfig;
import com.github.istin.dmtools.common.model.ITicket;
import com.github.istin.dmtools.common.tracker.TrackerClient;
import com.github.istin.dmtools.context.UriToObjectFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConfluenceModuleTest {

    private ConfluenceModule module;
    private KnowledgeBaseConfig originalConfig;

    @BeforeEach
    void setUp() throws Exception {
        module = new ConfluenceModule();
        originalConfig = BasicConfluence.CONFIG;
        KnowledgeBaseConfig testConfig = new KnowledgeBaseConfig();
        testConfig.setPath("https://confluence.example.com");
        testConfig.setAuth("dGVzdEBleGFtcGxlLmNvbTp0b2tlbg==");
        testConfig.setType(KnowledgeBaseConfig.Type.CONFLUENCE);
        BasicConfluence.CONFIG = testConfig;
        resetSingletonInstance();
    }

    @AfterEach
    void tearDown() throws Exception {
        BasicConfluence.CONFIG = originalConfig;
        resetSingletonInstance();
    }

    private static void resetSingletonInstance() throws Exception {
        java.lang.reflect.Field instanceField = BasicConfluence.class.getDeclaredField("instance");
        instanceField.setAccessible(true);
        instanceField.set(null, null);
    }

    @Test
    void testProvideConfluence_CreatesBasicConfluence() {
        Confluence confluence = module.provideConfluence();
        
        assertNotNull(confluence);
        assertTrue(confluence instanceof BasicConfluence);
    }

    @Test
    void testProvideConfluence_InjectsLazyFailingClientWhenAuthTokenMissing() throws Exception {
        // epam/dm.ai#912: getInstance() returns null for a missing credential (strict for
        // direct callers), but the Dagger graph needs a non-null binding — the module injects
        // a lazy-failing client (JiraModule-style) that only breaks when Confluence tools run
        KnowledgeBaseConfig noAuthConfig = new KnowledgeBaseConfig();
        noAuthConfig.setPath("https://confluence.example.com");
        noAuthConfig.setType(KnowledgeBaseConfig.Type.CONFLUENCE);
        BasicConfluence.CONFIG = noAuthConfig;
        try {
            resetSingletonInstance();
            Confluence confluence = module.provideConfluence();
            assertNotNull(confluence);
            assertTrue(confluence instanceof BasicConfluence);
        } finally {
            BasicConfluence.CONFIG = originalConfig;
            resetSingletonInstance();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void testProvideUriToObjectFactory_CreatesFactory() {
        TrackerClient<? extends ITicket> mockTrackerClient = (TrackerClient<? extends ITicket>) mock(TrackerClient.class);
        Confluence mockConfluence = mock(Confluence.class);
        SourceCodeFactory mockSourceCodeFactory = mock(SourceCodeFactory.class);
        
        UriToObjectFactory factory = module.provideUriToObjectFactory(
            mockTrackerClient, 
            mockConfluence, 
            mockSourceCodeFactory
        );
        
        assertNotNull(factory);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testProvideUriToObjectFactory_WithNullDependencies() {
        // UriToObjectFactory accepts null parameters, so this should not throw
        TrackerClient<? extends ITicket> nullTracker = null;
        Confluence nullConfluence = null;
        SourceCodeFactory nullFactory = null;
        
        UriToObjectFactory factory = module.provideUriToObjectFactory(
            nullTracker, 
            nullConfluence, 
            nullFactory
        );
        
        assertNotNull(factory, "Factory should be created even with null dependencies");
    }

    @Test
    void testProvideConfluence_Singleton() {
        Confluence confluence1 = module.provideConfluence();
        Confluence confluence2 = module.provideConfluence();
        
        assertNotNull(confluence1);
        assertNotNull(confluence2);
        // Both should be BasicConfluence instances
        assertTrue(confluence1 instanceof BasicConfluence);
        assertTrue(confluence2 instanceof BasicConfluence);
    }

    @Test
    void testModuleInstantiation() {
        ConfluenceModule newModule = new ConfluenceModule();
        assertNotNull(newModule);
        
        Confluence confluence = newModule.provideConfluence();
        assertNotNull(confluence);
    }
}
