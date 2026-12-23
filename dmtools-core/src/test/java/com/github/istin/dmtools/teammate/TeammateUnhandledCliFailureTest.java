package com.github.istin.dmtools.teammate;

import com.github.istin.dmtools.ai.AI;
import com.github.istin.dmtools.ai.agent.GenericRequestAgent;
import com.github.istin.dmtools.ai.agent.RequestDecompositionAgent;
import com.github.istin.dmtools.atlassian.confluence.Confluence;
import com.github.istin.dmtools.atlassian.jira.JiraClient;
import com.github.istin.dmtools.common.model.ITicket;
import com.github.istin.dmtools.common.tracker.TrackerClient;
import com.github.istin.dmtools.common.utils.CliCommandFailedException;
import com.github.istin.dmtools.common.utils.CommandLineUtils;
import com.github.istin.dmtools.context.ContextOrchestrator;
import com.github.istin.dmtools.context.UriToObjectFactory;
import com.github.istin.dmtools.index.mermaid.tool.MermaidIndexTools;
import com.github.istin.dmtools.job.JavaScriptExecutor;
import com.github.istin.dmtools.job.Params;
import com.github.istin.dmtools.job.ResultItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.MockitoAnnotations;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TeammateUnhandledCliFailureTest {

    private static class SpyTeammate extends Teammate {
        final Map<String, JavaScriptExecutor> executors = new HashMap<>();

        @Override
        protected JavaScriptExecutor js(String jsCode) {
            JavaScriptExecutor exec = executors.get(jsCode);
            return exec != null ? exec : super.js(jsCode);
        }
    }

    @Mock private AI ai;
    @Mock private GenericRequestAgent genericRequestAgent;
    @Mock private ContextOrchestrator contextOrchestrator;
    @Mock private UriToObjectFactory uriToObjectFactory;
    @Mock private Confluence confluence;
    @Mock private MermaidIndexTools mermaidIndexTools;
    @Mock private ITicket ticket;

    @TempDir Path tempDir;

    private AutoCloseable mocks;
    private TrackerClient<ITicket> trackerClient;
    private SpyTeammate teammate;
    private Teammate.TeammateParams params;
    private String savedUserDir;

    @BeforeEach
    void setUp() throws Exception {
        savedUserDir = System.getProperty("user.dir");
        mocks = MockitoAnnotations.openMocks(this);
        trackerClient = mock(TrackerClient.class);

        teammate = new SpyTeammate();
        teammate.trackerClient = trackerClient;
        teammate.ai = ai;
        teammate.genericRequestAgent = genericRequestAgent;
        teammate.contextOrchestrator = contextOrchestrator;
        teammate.uriToObjectFactory = uriToObjectFactory;
        teammate.confluence = confluence;
        teammate.mermaidIndexTools = mermaidIndexTools;
        teammate.instructionProcessor = new InstructionProcessor(null, tempDir.toString());
        teammate.agentParamsFileWriter = new AgentParamsFileWriter(teammate.instructionProcessor);

        params = new Teammate.TeammateParams();
        params.setAgentParams(new RequestDecompositionAgent.Result(
                "Role", "Req", new String[]{"Q"}, new String[]{"T"},
                new String[]{"I"}, "Info", "Fmt", "Few"));
        params.setInputJql("key = TEST-9");
        params.setSkipAIProcessing(true);
        params.setOutputType(Params.OutputType.none);

        when(ticket.getKey()).thenReturn("TEST-9");
        when(ticket.getTicketKey()).thenReturn("TEST-9");
        when(ticket.toText()).thenReturn("Ticket body");
        when(ticket.getAttachments()).thenReturn(Collections.emptyList());

        when(trackerClient.getTextFieldsOnly(any())).thenReturn("Fields");
        when(trackerClient.getExtendedQueryFields()).thenReturn(new String[]{"summary"});
        when(trackerClient.getComments(anyString(), any())).thenReturn(Collections.emptyList());
        when(trackerClient.tag(anyString())).thenAnswer(inv -> "[~" + inv.getArgument(0) + "]");
        doAnswer(inv -> {
            JiraClient.Performer<ITicket> p = inv.getArgument(0, JiraClient.Performer.class);
            p.perform(ticket);
            return null;
        }).when(trackerClient).searchAndPerform(any(JiraClient.Performer.class), anyString(), any());

        when(contextOrchestrator.summarize()).thenReturn(Collections.emptyList());
        when(uriToObjectFactory.createUriProcessingSources()).thenReturn(Collections.emptyList());
        System.setProperty("user.dir", tempDir.toString());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (savedUserDir != null) {
            System.setProperty("user.dir", savedUserDir);
        }
        if (mocks != null) {
            mocks.close();
        }
    }

    @Test
    void unhandledFatalCliFailurePostsErrorCommentAppliesOptInLabelAndFailsJob() throws Exception {
        params.setCliCommands(new String[]{"run-agent.sh"});
        params.setAlwaysPostComments(true);
        params.setInitiator("alice");
        params.setCiRunUrl("https://ci.example/runs/42");
        params.setErrorLabel("custom_cli_error");

        try (MockedStatic<CommandLineUtils> mocked = mockStatic(CommandLineUtils.class)) {
            mocked.when(() -> CommandLineUtils.runCommand(anyString(), any(), any(), any(), anyBoolean(), any(), anyInt()))
                    .thenThrow(new CliCommandFailedException("run-agent.sh", 127, "cursor-agent: command not found"));
            mocked.when(() -> CommandLineUtils.loadEnvironmentFromFile(anyString()))
                    .thenReturn(Map.of());

            RuntimeException ex = assertThrows(RuntimeException.class, () -> teammate.runJobImpl(params));
            assertTrue(ex.getMessage().contains("TEST-9"));
        }

        ArgumentCaptor<String> comments = ArgumentCaptor.forClass(String.class);
        verify(trackerClient, atLeastOnce()).postComment(eq("TEST-9"), comments.capture());
        assertTrue(comments.getAllValues().stream().anyMatch(c ->
                c.contains("❌ Teammate run failed") && c.contains("Exit code: 127") && c.contains("[~alice]")));
        assertTrue(comments.getAllValues().stream().noneMatch(c -> c.contains("✅ Teammate run completed")));
        verify(trackerClient).addLabelIfNotExists(ticket, "custom_cli_error");
    }

    @Test
    void unhandledFatalCliFailureDoesNotApplyAnyLabelByDefault() throws Exception {
        params.setCliCommands(new String[]{"run-agent.sh"});
        params.setAlwaysPostComments(true);

        try (MockedStatic<CommandLineUtils> mocked = mockStatic(CommandLineUtils.class)) {
            mocked.when(() -> CommandLineUtils.runCommand(anyString(), any(), any(), any(), anyBoolean(), any(), anyInt()))
                    .thenThrow(new CliCommandFailedException("run-agent.sh", 2, "fatal crash"));
            mocked.when(() -> CommandLineUtils.loadEnvironmentFromFile(anyString()))
                    .thenReturn(Map.of());

            assertThrows(RuntimeException.class, () -> teammate.runJobImpl(params));
        }

        verify(trackerClient, never()).addLabelIfNotExists(any(), anyString());
    }

    @Test
    void jsOnlyOrchestratorWithoutCliCommandsStillSucceeds() throws Exception {
        JavaScriptExecutor postExec = mock(JavaScriptExecutor.class);
        when(postExec.mcp(any(), any(), any(), any())).thenReturn(postExec);
        when(postExec.withJobContext(any(), any(), any())).thenReturn(postExec);
        when(postExec.with(anyString(), any())).thenReturn(postExec);
        when(postExec.execute()).thenReturn(null);
        teammate.executors.put("agents/js/retryMergePR.js", postExec);
        params.setPostJSAction("agents/js/retryMergePR.js");

        List<ResultItem> results = teammate.runJobImpl(params);

        assertEquals(1, results.size());
        verify(postExec).execute();
        verify(trackerClient, never()).addLabelIfNotExists(any(), anyString());
    }
}
