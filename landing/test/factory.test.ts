import { describe, it, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { parse } from 'yaml';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  defaults,
  validate,
  renderFiles,
  renderQualityWorkflow,
  prBody,
  createRepo,
  ensureLabels,
  ensureGitlabLabels,
  listLabels,
  listGitlabLabels,
  FACTORY_LABELS,
  QUALITY_PRESETS,
  TOOLCHAINS,
  SCM,
  listRepos,
  checkGitlabToken,
  normalizeGitlabBaseUrl,
  TOKEN_LINKS,
  renderGitlabFiles,
  renderGitlabMachineSmFiles,
  loadGitlabTemplates,
  GITLAB_TEMPLATE_NAMES,
  GITLAB_WORKFLOW_SOURCE,
  GITLAB_FACTORY_HOME_REF,
  GITLAB_QUALITY_HOME_REF,
  GITLAB_QUALITY_FILE,
  type GitlabTemplates,
  ensureGitlabIssueEventWebhook,
  removeGitlabIssueEventWebhook,
  putGitlabVariables,
  createGitlabMergeRequest,
  requiredSecrets,
  isCiEnabled,
  isFaUniversalEnabled,
  isFaMemoryEnabled,
  renderFahConfig,
  type FactoryConfig,
  isSetupArtifactEnabled,
  SETUP_ARTIFACT_ZIP_PATH,
  SETUP_ARTIFACT_SIDECAR_PATH,
  SETUP_PACKS_DIR,
} from '../src/lib/factory.ts';
import { fetchSetupArtifact } from '../src/lib/factory-artifact.ts';

const here = dirname(fileURLToPath(import.meta.url));
const gitlabRevision = 'a'.repeat(40);
const gitlabTemplates = Object.fromEntries(GITLAB_TEMPLATE_NAMES.map((name) => [
  name, readFileSync(resolve(here, 'fixtures/gitlab', name), 'utf8'),
])) as GitlabTemplates;

describe('GitLab parent workflow loading', () => {
  const originalFetch = globalThis.fetch;
  afterEach(() => { globalThis.fetch = originalFetch; });

  it('loads all templates from the requested parent branch without credentials', async () => {
    const calls: { url: string; init?: RequestInit }[] = [];
    globalThis.fetch = (async (input, init) => {
      const url = String(input);
      calls.push({ url, init });
      const name = url.split('/').at(-1) as keyof GitlabTemplates;
      return new Response(gitlabTemplates[name]);
    }) as typeof fetch;
    const controller = new AbortController();
    assert.deepEqual(await loadGitlabTemplates(controller.signal), gitlabTemplates);
    assert.equal(calls.length, GITLAB_TEMPLATE_NAMES.length);
    for (const { url, init } of calls) {
      assert.ok(url.startsWith('https://raw.githubusercontent.com/IstiN/dmtools-agentic-workflows/feat/gitlab-agent-workflows/gitlab/'));
      assert.equal(init?.credentials, 'omit');
      assert.equal(init?.headers, undefined, 'GitLab tokens must never be sent to the parent repository');
      assert.equal(init?.signal, controller.signal);
    }
    assert.equal(GITLAB_WORKFLOW_SOURCE.ref, 'feat/gitlab-agent-workflows');
  });

  for (const status of [404, 500]) {
    it(`rejects HTTP ${status} instead of using local templates`, async () => {
      globalThis.fetch = (async () => new Response('unavailable', { status })) as typeof fetch;
      await assert.rejects(loadGitlabTemplates(), new RegExp(`Failed to load GitLab template.*HTTP ${status}`));
    });
  }

  it('rejects empty templates', async () => {
    globalThis.fetch = (async () => new Response(' \n')) as typeof fetch;
    await assert.rejects(loadGitlabTemplates(), /GitLab template.*is empty/);
  });

  it('propagates network and cancellation failures', async () => {
    globalThis.fetch = (async () => { throw new Error('network unavailable'); }) as typeof fetch;
    await assert.rejects(loadGitlabTemplates(), /network unavailable/);
    globalThis.fetch = (async (_input, init) => {
      init?.signal?.throwIfAborted();
      return new Response('');
    }) as typeof fetch;
    const controller = new AbortController();
    controller.abort();
    await assert.rejects(loadGitlabTemplates(controller.signal), { name: 'AbortError' });
  });

  it('uses the fetched parent content when rendering setup files', async () => {
    globalThis.fetch = (async (input) => {
      const name = String(input).split('/').at(-1) as keyof GitlabTemplates;
      return new Response(name === 'gitlab-ci.yml'
        ? `# parent workflow revision\n${gitlabTemplates[name]}`
        : gitlabTemplates[name]);
    }) as typeof fetch;
    const files = renderGitlabFiles(validConfig(), await loadGitlabTemplates());
    assert.match(files.find((file) => file.path === '.gitlab-ci.yml')!.content, /^# parent workflow revision/);
  });

  it('sources the entire automatic lifecycle and account selector from downloaded templates', () => {
    const names = [
      'gitlab-auto-ci.yml', 'gitlab-factory-common.sh', 'gitlab-factory-job.sh',
      'gitlab-factory-lifecycle.sh', 'gitlab-factory-intake.sh', 'gitlab-factory-rework.sh',
      'gitlab-factory-select-teammate.sh',
    ] as const;
    const templates = { ...gitlabTemplates };
    for (const name of names) templates[name] = `# fetched:${name}\n${templates[name]}`;
    const files = renderGitlabFiles(validConfig({ gitlabAutoLifecycle: true, gitlabMultipleTeammates: true }), templates);
    for (const name of names) {
      assert.ok(files.some((file) => file.content.includes(`# fetched:${name}`)), `${name} must come from the parent`);
    }
  });

  it('generates a scheduled and manually selectable GitLab machine SM workflow', () => {
    const files = renderGitlabMachineSmFiles(validConfig());
    const machineSm = files[0].content;
    const teammate = files[1].content;
    assert.match(machineSm, /gitlab\/factory-sm\.yml/);
    assert.match(GITLAB_FACTORY_HOME_REF, /^[0-9a-f]{40}$/);
    assert.ok(machineSm.includes(`dmtools-agentic-workflows/${GITLAB_FACTORY_HOME_REF}/gitlab/factory-sm.yml`));
    assert.ok(machineSm.includes(`FACTORY_HOME_REF: "${GITLAB_FACTORY_HOME_REF}"`));
    assert.match(machineSm, /local: ai-teammate\.yml/);
    assert.match(machineSm, /^factory-sm:\n/m);
    assert.match(machineSm, /^factory-sm:\n  extends: \.factory-sm/m);
    assert.match(machineSm, /CI_PIPELINE_SOURCE == "schedule"/);
    assert.doesNotMatch(machineSm, /DMTOOLS_AI_TEAMMATE_SCAN/);
    assert.match(machineSm, /CI_PIPELINE_SOURCE == "web" && \$DMTOOLS_MACHINE_SM == "true"/);
    assert.match(machineSm, /SM_DRY_RUN: "false"/);
    assert.match(machineSm, /SM_DRY_RUN: "true"/);
    assert.match(machineSm, /SM_MACHINE_AUTHOR: "ai-teammate"/);
    assert.match(machineSm, /^factory-sm:[\s\S]*?\n  variables:\n(?:    #[^\n]*\n)?    SM_MACHINE_AUTHOR: "ai-teammate"/m,
      'job variables inherited from .factory-sm override the global machine author');
    assert.match(machineSm, /FACTORY_ISSUE:\n    value: ""/);
    assert.match(machineSm, /FACTORY_MR:\n    value: ""/);
    assert.match(machineSm, /FACTORY_LEG:\n    value: ""/);
    assert.match(machineSm, /project-local issue IID for the ai-teammate job/);
    assert.match(machineSm, /project-local merge request IID for the ai-teammate job/);
    assert.match(machineSm, /DMTOOLS_GITLAB_INSTALL_TOOLS: "true"/);
    assert.match(machineSm, /DMTOOLS_GITLAB_FACTORY_HELPERS: "true"/);
    assert.doesNotMatch(machineSm, /apt-get|curl |before_script|^\.dmtools-/m, 'setup logic comes from the shared template');
    assert.doesNotMatch(machineSm, /dmtools run sm_gitlab@latest/);
    assert.doesNotMatch(machineSm, /@@GITLAB_TOKEN_MAPPING@@/);
    assert.doesNotMatch(machineSm, /@@[A-Z_]+@@/);
    assert.deepEqual(files.map((file) => file.path), [
      '.gitlab-ci.yml',
      'ai-teammate.yml',
      '.dmtools/config.js',
      '.dmtools/runners/fa-bug-dev.json',
      '.dmtools/runners/fa-story-dev.json',
      '.dmtools/runners/fa-review.json',
      '.dmtools/runners/fa-rework.json',
    ]);
    assert.match(teammate, /gitlab\/factory-teammate\.yml/);
    assert.ok(teammate.includes(`dmtools-agentic-workflows/${GITLAB_FACTORY_HOME_REF}/gitlab/factory-teammate.yml`));
    assert.match(teammate, /^ai-teammate:\n  extends: \.factory-teammate/m);
    assert.ok(teammate.includes(`FACTORY_HOME_REF: "${GITLAB_FACTORY_HOME_REF}"`));
    assert.match(teammate, /FACTORY_ISSUE/);
    assert.match(teammate, /FACTORY_MR/);
    assert.match(teammate, /^ai-teammate-auto:\n  extends: \.factory-teammate/m);
    assert.match(teammate, /AGENT_HANDLE: "\$DMTOOLS_AI_DEV_USERNAME"/);
    assert.match(teammate, /^ai-teammate-auto:[\s\S]*?\$DMTOOLS_AI_TEAMMATE_SCAN == "true" && \(\(\$FACTORY_ISSUE != "" && \$FACTORY_MR == ""\) \|\| \(\$FACTORY_ISSUE == "" && \$FACTORY_MR != ""\)\)'/m,
      'scan dispatches issue and MR review/rework anchors');
    assert.doesNotMatch(teammate, /^ai-teammate-scan:|^\.ai-teammate-/m, 'scan and helper jobs come from the shared template');
    assert.doesNotMatch(teammate.split(/^# Merge bot:/m)[0], /curl |jq |apt-get/, 'teammate caller must not duplicate shared shell logic');
    assert.doesNotMatch(teammate, /@@GITLAB_TOKEN_MAPPING@@/);
    assert.doesNotMatch(teammate, /@@[A-Z_]+@@/);
    const machineConfig = files.find((file) => file.path === '.dmtools/config.js')!;
    assert.match(machineConfig.content, /machineAuthor: 'ai-teammate'/);
    assert.match(machineConfig.content, /bug: '.dmtools\/runners\/fa-bug-dev\.json'/);
    assert.match(machineConfig.content, /story: '.dmtools\/runners\/fa-story-dev\.json'/);
    assert.match(machineConfig.content, /review: '.dmtools\/runners\/fa-review\.json'/);
    assert.match(machineConfig.content, /rework: '.dmtools\/runners\/fa-rework\.json'/);
    const storyRunner = JSON.parse(files.find((file) => file.path === '.dmtools/runners/fa-story-dev.json')!.content);
    assert.equal(storyRunner.params.envVariables.DEFAULT_TRACKER, 'gitlab');
    assert.equal(storyRunner.params.envVariables.DEFAULT_SCM, 'gitlab');
    assert.equal(storyRunner.params.envVariables.GITLAB_BASE_PATH, 'https://gitlab.com');
    for (const path of ['.dmtools/runners/fa-bug-dev.json', '.dmtools/runners/fa-story-dev.json']) {
      const devRunner = JSON.parse(files.find((file) => file.path === path)!.content);
      assert.equal(devRunner.params.customParams.scmProvider, 'gitlab', `${path} must create GitLab MRs`);
      assert.equal(devRunner.params.customParams.targetRepository.owner, 'acme');
      assert.equal(devRunner.params.customParams.targetRepository.repo, 'demo');
      assert.equal(devRunner.params.customParams.targetRepository.workingDir, '.');
      assert.ok(devRunner.params.cliPrompts.some((prompt: string) => /first line must be exactly "Closes #<IID>"/.test(prompt)));
      assert.equal(devRunner.params.postJSAction, undefined, 'pack post-action must commit, push and create the MR');
    }
    const reworkRunner = JSON.parse(files.find((file) => file.path === '.dmtools/runners/fa-rework.json')!.content);
    assert.equal(reworkRunner.params.customParams.scmProvider, 'gitlab');
    assert.equal(reworkRunner.params.customParams.targetRepository.owner, 'acme');
    for (const action of ['preJSAction', 'preCliJSAction', 'postJSAction']) {
      assert.equal(reworkRunner.params[action], undefined, `rework must keep the pack ${action} that pushes to the MR`);
    }
    assert.doesNotMatch(JSON.stringify(reworkRunner), /DMTOOLS_REWORK_CONTEXT/);
    const reviewRunner = JSON.parse(files.find((file) => file.path === '.dmtools/runners/fa-review.json')!.content);
    assert.equal(reviewRunner.params.customParams.scmProvider, 'gitlab');
    assert.equal(reviewRunner.params.customParams.targetRepository.repo, 'demo');
    assert.equal(reviewRunner.params.postJSAction, undefined, 'review must keep the pack publisher');
    assert.doesNotMatch(JSON.stringify(reviewRunner), /DMTOOLS_REVIEW_CONTEXT/);
    assert.ok(reviewRunner.params.cliPrompts.includes('pack:instructions/pr_review/review_verdict_rules.md'));
    assert.ok(reviewRunner.params.cliPrompts.some((prompt: string) => /top-level "decision" field/.test(prompt)));
    for (const auto of [true, false]) {
      const review = JSON.parse(renderGitlabMachineSmFiles(validConfig({ gitlabAutoLifecycle: auto }))
        .find((file) => file.path === '.dmtools/runners/fa-review.json')!.content);
      assert.equal(review.params.preCliJSAction, undefined);
    }
    const multiTeammateWorkflow = renderGitlabMachineSmFiles(validConfig({
      gitlabMultipleTeammates: true,
      gitlabDev: 'dev-bot',
    }));
    const multiMachineSm = multiTeammateWorkflow[0].content;
    const multiTeammate = multiTeammateWorkflow[1].content;
    const multiMachineConfig = multiTeammateWorkflow.find((file) => file.path === '.dmtools/config.js')!;
    assert.match(multiMachineSm, /SM_MACHINE_AUTHOR: "dev-bot"/);
    assert.match(multiMachineSm, /DMTOOLS_GITLAB_TEAMMATES: "multiple"/);
    assert.match(machineSm, /DMTOOLS_GITLAB_TEAMMATES: "single"/);
    assert.match(multiTeammate, /AGENT_HANDLE: "dev-bot"/);
    for (const content of [machineSm, multiMachineSm, teammate, multiTeammate]) {
      assert.doesNotMatch(content, /GITLAB_TOKEN: "\$GITLAB_(DEV|REVIEWER)_TOKEN"/);
      assert.doesNotMatch(content, /@@/);
    }
    for (const content of [machineSm, multiMachineSm]) {
      assert.doesNotMatch(content, /^default:/m);
      assert.match(content, /^factory-sm:\n  extends: \.factory-sm\n  image: eclipse-temurin:21-jdk/m);
      assert.match(content, /^ai-teammate-scan:\n  image: eclipse-temurin:21-jdk/m);
    }
    assert.match(multiTeammate, /ai-teammate:[\s\S]*?GITLAB_REVIEWER_HANDLE: "ai-reviewer"/);
    assert.match(multiTeammate, /ai-teammate-auto:[\s\S]*?GITLAB_REVIEWER_HANDLE: "ai-reviewer"/);
    assert.doesNotMatch(teammate, /GITLAB_REVIEWER_HANDLE: "/);
    assert.match(multiMachineConfig.content, /machineAuthor: 'dev-bot'/);
    for (const [content, mode] of [[teammate, 'single'], [multiTeammate, 'multi']] as const) {
      for (const job of ['ai-teammate', 'ai-teammate-auto']) {
        const body = content.split(`\n${job}:\n`)[1].split(/\n\n/)[0];
        assert.equal(body.match(/^  variables:$/gm)?.length, 1, `${job} must have one variables block (${mode})`);
        assert.match(body, /FACTORY_HOME_REF: "[0-9a-f]{40}"/);
        assert.match(body, /resource_group: teammate-\$CI_PROJECT_ID-\$FACTORY_ISSUE-\$FACTORY_MR/);
        assert.doesNotMatch(body, /^  (before_script|script|after_script):/m, `${job} must inherit the shared lifecycle (${mode})`);
      }
    }
    assert.doesNotMatch(multiTeammate, /@@GITLAB_TOKEN_VARIABLE@@/);
  });

  it('creates GitLab machine SM setup without requesting parent templates', async () => {
    const calls: string[] = [];
    globalThis.fetch = (async (input) => {
      const url = String(input);
      calls.push(url);
      if (url.endsWith('/projects/team%2Fapp')) {
        return new Response(JSON.stringify({ default_branch: 'main' }), { status: 200 });
      }
      if (url.endsWith('/repository/branches/main')) {
        return Response.json({ commit: { id: gitlabRevision } });
      }
      if (url.endsWith('/merge_requests')) {
        return new Response(JSON.stringify({ web_url: 'https://gitlab.example.com/team/app/-/merge_requests/1' }), { status: 201 });
      }
      if (url.includes('/repository/files/')) {
        return new Response(JSON.stringify({ message: '404 File Not Found' }), { status: 404 });
      }
      return new Response(JSON.stringify({ id: 1 }), { status: 201 });
    }) as typeof fetch;
    try {
      await createGitlabMergeRequest('token', 'team/app', 'https://gitlab.example.com',
        validConfig({ repo: 'team/app', ciEnabled: false }));
      assert.ok(calls.some((url) => url.endsWith('/repository/commits')));
      assert.ok(!calls.some((url) => url.startsWith('https://raw.githubusercontent.com/')));
    } finally {
      globalThis.fetch = originalFetch;
    }
  });

  it('preserves existing GitLab runner configuration in the setup merge request', async () => {
    const calls: { url: string; init?: RequestInit }[] = [];
    const logs: string[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, init });
      if (url.endsWith('/projects/team%2Fapp')) {
        return new Response(JSON.stringify({ default_branch: 'main' }), { status: 200 });
      }
      if (url.endsWith('/repository/branches/main')) {
        return Response.json({ commit: { id: gitlabRevision } });
      }
      if (url.includes('/repository/files/.dmtools%2Fconfig.js?') ||
          url.includes('/repository/files/.dmtools%2Frunners%2Ffa-bug-dev.json?')) {
        return new Response(JSON.stringify({ file_name: 'config.js' }), { status: 200 });
      }
      if (url.includes('/repository/files/')) {
        return new Response(JSON.stringify({ message: '404 File Not Found' }), { status: 404 });
      }
      if (url.endsWith('/merge_requests')) {
        return new Response(JSON.stringify({ web_url: 'https://gitlab.example.com/team/app/-/merge_requests/1' }), { status: 201 });
      }
      return new Response(JSON.stringify({ id: 1 }), { status: 201 });
    }) as typeof fetch;
    try {
      await createGitlabMergeRequest('token', 'team/app', 'https://gitlab.example.com',
        validConfig({ repo: 'team/app', ciEnabled: false }), (message) => logs.push(message));
      const commit = calls.find((call) => call.url.endsWith('/repository/commits'));
      const actions = JSON.parse(String(commit?.init?.body)).actions as { file_path: string }[];
      assert.ok(!actions.some((action) => action.file_path === '.dmtools/config.js'));
      assert.ok(!actions.some((action) => action.file_path === '.dmtools/runners/fa-bug-dev.json'));
      assert.ok(logs.some((message) => message.includes('preserved existing runner configuration files')));
      const mergeRequest = calls.find((call) => call.url.endsWith('/merge_requests'));
      assert.match(JSON.parse(String(mergeRequest?.init?.body)).description, /Existing runner configuration files were preserved/);
    } finally {
      globalThis.fetch = originalFetch;
    }
  });
});

describe('GitLab factory templates', () => {
  const multiConfig = () => validConfig({
    gitlabMultipleTeammates: true,
    gitlabDev: 'custom-dev',
    gitlabReviewer: 'custom-reviewer',
  });

  it('requires distinct valid accounts only in GitLab multiple-teammate mode', () => {
    const config = multiConfig();
    assert.deepEqual(validate(config, 'gitlab'), {});
    assert.equal(validate({ ...config, machine: '' }, 'gitlab').machine, undefined);
    for (const key of ['gitlabDev', 'gitlabReviewer'] as const) {
      for (const value of ['', 'bad username', "bad'username"]) {
        assert.ok(validate({ ...config, [key]: value }, 'gitlab')[key]);
        assert.throws(() => renderGitlabFiles({ ...config, [key]: value }, gitlabTemplates), /username/);
      }
    }
    assert.match(validate({ ...config, gitlabReviewer: 'CUSTOM-DEV' }, 'gitlab').gitlabReviewer, /different/);
    assert.deepEqual(validate({ ...config, gitlabDev: '', gitlabReviewer: '' }, 'github'), {});
  });

  it('lists separate GitLab token fields with the selected account names', () => {
    const secrets = requiredSecrets(multiConfig(), 'gitlab');
    assert.deepEqual(secrets.slice(0, 2).map((secret) => secret.name), ['GITLAB_DEV_TOKEN', 'GITLAB_REVIEWER_TOKEN']);
    assert.match(secrets[0].hint, /custom-dev/);
    assert.match(secrets[1].hint, /custom-reviewer/);
    assert.ok(!secrets.some((secret) => secret.name === 'GITLAB_TOKEN'));
    assert.equal(secrets[2].name, 'SOURCE_GITHUB_TOKEN');
    assert.match(secrets[2].hint, /release repositories/);
    assert.equal(requiredSecrets({ ...multiConfig(), gitlabMultipleTeammates: false }, 'gitlab')[0].name, 'GITLAB_TOKEN');
    assert.ok(requiredSecrets({ ...multiConfig(), gitlabMultipleTeammates: false }, 'gitlab')
      .some((secret) => secret.name === 'SOURCE_GITHUB_TOKEN'));
    assert.equal(requiredSecrets(multiConfig(), 'github')[0].name, 'SOURCE_GITHUB_TOKEN');
  });

  it('routes GitLab jobs, poller work and manual reviews to their account tokens', () => {
    const files = renderGitlabFiles(multiConfig(), gitlabTemplates);
    const pipeline = files.find((file) => file.path === '.gitlab-ci.yml')!.content;
    for (const job of ['poll-assigned-issues', 'ai-teammate', 'review-merge-request', 'rework-merge-request', 'merge-approved-merge-request']) {
      const token = job === 'review-merge-request' || job === 'merge-approved-merge-request' ? 'GITLAB_REVIEWER_TOKEN' : 'GITLAB_DEV_TOKEN';
      assert.ok(pipeline.includes(`${job}:\n  variables:\n    GITLAB_TOKEN: "$${token}"`));
    }
    assert.match(pipeline, /select_gitlab_teammate "\$DMTOOLS_AGENT_CONFIG"/);
    assert.match(pipeline, /author" != 'custom-dev'/);
    const poller = files.find((file) => file.path.endsWith('gitlab-factory-poll-issues.sh'))!.content;
    assert.match(poller, /machine='custom-dev'/);
    assert.equal(poller.match(/select_gitlab_teammate "\$config"/g)?.length, 2);
    assert.match(poller, /select_gitlab_teammate merge/);
    const selector = files.find((file) => file.path.endsWith('gitlab-factory-select-teammate.sh'))!.content;
    for (const role of ['dev', 'rework-merge-request', '.dmtools/runners/fa-story-dev.json', '.dmtools/runners/fa-rework.json',
      'review-merge-request', '.dmtools/runners/fa-review.json', 'merge', 'merge-approved-merge-request']) {
      const result = spawnSync('bash', ['-c', `${selector}\nselect_gitlab_teammate "$1"\nprintf '%s' "$GITLAB_TOKEN"`, '--', role], {
        encoding: 'utf8',
        env: { GITLAB_DEV_TOKEN: 'dev-test-token', GITLAB_REVIEWER_TOKEN: 'review-test-token' },
      });
      assert.equal(result.status, 0, result.stderr);
      assert.equal(result.stdout, /review|merge-approved|^merge$/.test(role) ? 'review-test-token' : 'dev-test-token');
    }
    for (const role of ['dev', 'merge']) {
      const result = spawnSync('bash', ['-c', `${selector}\nselect_gitlab_teammate "$1"`, '--', role], { encoding: 'utf8', env: {} });
      assert.notEqual(result.status, 0);
      assert.match(result.stderr, /Set the GITLAB_(DEV|REVIEWER)_TOKEN/);
    }
    for (const file of files.filter((file) => file.path.endsWith('.sh'))) {
      const result = spawnSync('bash', ['-n'], { input: file.content, encoding: 'utf8' });
      assert.equal(result.status, 0, result.stderr);
    }
    assert.ok(!renderGitlabFiles(validConfig(), gitlabTemplates).some((file) => file.path.endsWith('gitlab-factory-select-teammate.sh')));
    assert.deepEqual(renderFiles(multiConfig()), renderFiles(validConfig()));
  });

  it('fails explicitly when parent templates cannot route multiple teammates safely', () => {
    assert.throws(() => renderGitlabFiles(multiConfig(), { ...gitlabTemplates, 'gitlab-ci.yml': 'changed parent' }),
      /incompatible with factory setup/);
  });

  const template = (name: string) =>
    readFileSync(resolve(here, 'fixtures/gitlab', name), 'utf8');
  const withReworkJobs = (pipeline: string) => pipeline
    .replace('dmtools run .dmtools/runners/fa-rework.json --inputTicketId "$CI_MERGE_REQUEST_IID"',
      'bash .dmtools/scripts/gitlab-factory-rework.sh "$CI_MERGE_REQUEST_IID"')
    .replace('      dmtools run "$DMTOOLS_AGENT_CONFIG" --inputTicketId "$DMTOOLS_TICKET_ID"',
      `      if [ "$DMTOOLS_AGENT_CONFIG" = '.dmtools/runners/fa-rework.json' ]; then
        bash .dmtools/scripts/gitlab-factory-rework.sh "$DMTOOLS_TICKET_ID"
      else
        dmtools run "$DMTOOLS_AGENT_CONFIG" --inputTicketId "$DMTOOLS_TICKET_ID"
      fi`);

  const qualityCases = [
    { preset: 'crap4js', toolchain: 'node', version: '24', fallback: '22' },
    { preset: 'crap4dart', toolchain: 'flutter', version: '3.32', fallback: 'stable' },
    { preset: 'crap4java', toolchain: 'java', version: '17', fallback: '21' },
    { preset: 'crap4py', toolchain: 'python', version: '3.13', fallback: '3.12' },
    { preset: 'crap4go', toolchain: 'go', version: '1.24', fallback: '1.23' },
  ] as const;

  for (const { preset, toolchain, version, fallback } of qualityCases) {
    for (const customVersion of [false, true]) {
      it(`renders ${preset} as a pinned shared quality job with ${customVersion ? 'custom' : 'default'} version`, () => {
        const config = validConfig({
          machine: 'factory-bot',
          baseBranch: 'release/test',
          qualityPreset: preset,
          toolchains: customVersion ? { [toolchain]: version } : {},
        });
        const files = renderGitlabFiles(config, gitlabTemplates);
        const pipeline = files.find((file) => file.path === '.gitlab-ci.yml')!.content;
        assert.equal(pipeline, withReworkJobs(template('gitlab-ci.yml')
          .replaceAll('@@QUALITY_JOB@@', `include:\n  - local: ${GITLAB_QUALITY_FILE}\n`)
          .replaceAll('@@MACHINE@@', config.machine)));
        assert.doesNotMatch(pipeline, /@@[A-Z_]+@@/);
        const quality = parse(files.find((file) => file.path === GITLAB_QUALITY_FILE)!.content)['dmtools-quality'];
        assert.equal(quality.extends, `.factory-quality-${preset}`);
        assert.equal(quality.image, preset === 'crap4dart'
          ? 'ubuntu:24.04'
          : preset === 'crap4js'
            ? `node:${customVersion ? version : fallback}`
            : preset === 'crap4java'
              ? `eclipse-temurin:${customVersion ? version : fallback}-jdk`
              : preset === 'crap4py'
                ? `python:${customVersion ? version : fallback}`
                : `golang:${customVersion ? version : fallback}`);
        assert.ok(parse(files.find((file) => file.path === GITLAB_QUALITY_FILE)!.content).include[0].remote
          .endsWith(`/${GITLAB_QUALITY_HOME_REF}/gitlab/factory-quality.yml`));
        if (preset === 'crap4dart') {
          assert.equal(quality.variables.DMTOOLS_QUALITY_FLUTTER_VERSION, customVersion ? version : fallback);
        }
      });
    }
  }

  for (const config of [
    validConfig({ qualityPreset: 'none' }),
    validConfig({ ciEnabled: false, qualityPreset: 'crap4js' }),
  ]) {
    it(`omits quality stage and job when ${config.ciEnabled === false ? 'CI is disabled' : 'no preset is selected'}`, () => {
      const pipeline = renderGitlabFiles(config, gitlabTemplates).find((file) => file.path === '.gitlab-ci.yml')!.content;
      assert.equal(pipeline, withReworkJobs(template('gitlab-ci.yml')
        .replace('  - quality\n', '')
        .replaceAll('@@QUALITY_JOB@@', '')
        .replaceAll('@@MACHINE@@', config.machine)));
      assert.doesNotMatch(pipeline, /@@[A-Z_]+@@/);
      assert.ok(!renderGitlabFiles(config, gitlabTemplates).some((file) => file.path === GITLAB_QUALITY_FILE));
    });
  }

  it('renders shell templates with configuration and preserves valid Bash syntax', () => {
    const config = validConfig({ machine: 'factory-bot', baseBranch: 'release/test' });
    const files = renderGitlabFiles(config, gitlabTemplates);
    for (const name of ['gitlab-factory-poll-issues.sh', 'gitlab-factory-publish-review.sh']) {
      const script = files.find((file) => file.path === `.dmtools/scripts/${name}`)!.content;
      assert.ok(script.startsWith(template(name)
        .split('\npage=1\n')[0]
        .replaceAll('@@MACHINE@@', config.machine)
        .replaceAll('@@BASE_BRANCH@@', config.baseBranch)));
      assert.doesNotMatch(script, /@@[A-Z_]+@@/);
      const syntax = spawnSync('bash', ['-n'], { input: script, encoding: 'utf8' });
      assert.equal(syntax.status, 0, syntax.stderr);
    }
  });
});

function validConfig(overrides: Partial<FactoryConfig> = {}): FactoryConfig {
  return {
    ...defaults,
    gitlabAutoLifecycle: false,
    repo: 'acme/demo',
    ...overrides,
  };
}

describe('Source control options', () => {
  it('makes GitLab available in the factory selector', () => {
    assert.deepEqual(SCM.find((option) => option.id === 'gitlab'), {
      id: 'gitlab',
      label: 'GitLab',
      available: true,
    });
  });

  it('accepts nested GitLab namespaces in repository paths', () => {
    assert.equal(validate(validConfig({ repo: 'team/platform/service' }), 'gitlab').repo, undefined);
    assert.equal(validate(validConfig({ repo: 'team' }), 'gitlab').repo, 'Use group/project');
  });

  it('does not require GitHub CI settings for the GitLab machine SM workflow', () => {
    const config = validConfig({ ciFile: '', ciName: '', checks: [] });
    assert.deepEqual(validate(config, 'gitlab'), {});
  });

  it('normalizes GitLab instance URLs, including self-managed path prefixes', () => {
    assert.equal(normalizeGitlabBaseUrl('https://gitlab.example.com/'), 'https://gitlab.example.com');
    assert.equal(normalizeGitlabBaseUrl('https://git.example.com/gitlab/api/v4/'), 'https://git.example.com/gitlab');
    assert.equal(normalizeGitlabBaseUrl('http://localhost:8080/gitlab'), 'http://localhost:8080/gitlab');
    assert.throws(() => normalizeGitlabBaseUrl('ftp://gitlab.example.com'), /must use HTTPS/);
    assert.throws(() => normalizeGitlabBaseUrl('http://gitlab.example.com'), /must use HTTPS/);
    assert.throws(() => normalizeGitlabBaseUrl('https://user:pass@gitlab.example.com'), /cannot include credentials/);
    assert.equal(
      TOKEN_LINKS.setupGitlab('https://gitlab.example.com/gitlab'),
      'https://gitlab.example.com/gitlab/-/user_settings/personal_access_tokens',
    );
  });

  it('lists writable GitLab projects using a personal access token', async () => {
    const origFetch = globalThis.fetch;
    const calls: { url: string; init?: RequestInit }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), init });
      return new Response(JSON.stringify([
        { path_with_namespace: 'team/platform/service', visibility: 'private' },
        { path_with_namespace: 'team/public-tool', visibility: 'public' },
      ]), { status: 200 });
    }) as typeof fetch;

    try {
      const repos = await listRepos('glpat_test-token-123456789', 'gitlab', 'https://gitlab.example.com/gitlab');
      assert.deepEqual(repos, [
        { full_name: 'team/platform/service', private: true },
        { full_name: 'team/public-tool', private: false },
      ]);
      assert.match(calls[0].url, /^https:\/\/gitlab\.example\.com\/gitlab\/api\/v4\/projects\?.*min_access_level=30/);
      assert.equal(new Headers(calls[0].init?.headers).get('PRIVATE-TOKEN'), 'glpat_test-token-123456789');
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('checks a GitLab personal access token against the authenticated user endpoint', async () => {
    const origFetch = globalThis.fetch;
    let request: { url: string; init?: RequestInit } | undefined;
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      request = { url: String(input), init };
      return new Response(JSON.stringify({ username: 'alice' }), { status: 200 });
    }) as typeof fetch;

    try {
      const result = await checkGitlabToken('glpat_test-token-123456789', 'https://gitlab.example.com/gitlab/');
      assert.equal(request?.url, 'https://gitlab.example.com/gitlab/api/v4/user');
      assert.equal(new Headers(request?.init?.headers).get('PRIVATE-TOKEN'), 'glpat_test-token-123456789');
      assert.equal(result.login, 'alice');
      assert.equal(result.kind, 'personal access');
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('renders GitLab-native factory jobs and configures GitLab runner settings', () => {
    const cfg = validConfig();
    const files = renderGitlabFiles(cfg, gitlabTemplates, 'https://gitlab.example.com/gitlab');
    assert.ok(files.some((file) => file.path === '.gitlab-ci.yml'));
    assert.ok(files.every((file) => !file.path.startsWith('.github/')));
    assert.ok(files.some((file) => file.path === '.dmtools/config.js'));
    const story = files.find((file) => file.path === '.dmtools/runners/fa-story-dev.json');
    assert.ok(story);
    assert.match(story.content, /"DEFAULT_TRACKER": "gitlab"/);
    assert.match(story.content, /"DEFAULT_SCM": "gitlab"/);
    assert.match(story.content, /"GITLAB_BASE_PATH": "https:\/\/gitlab\.example\.com\/gitlab"/);
    assert.match(story.content, /"GITLAB_WORKSPACE": "acme"/);
    assert.match(story.content, /"GITLAB_REPOSITORY": "demo"/);
    assert.equal(JSON.parse(story.content).params.customParams.scmProvider, undefined,
      'lifecycle scripts create MRs themselves; the pack must not create a second one');
    const review = files.find((file) => file.path === '.dmtools/runners/fa-review.json');
    assert.ok(review);
    assert.equal(JSON.parse(review.content).params.requireCliOutputFile, false);
    assert.equal(JSON.parse(review.content).params.cleanupOutputsFolder, false);
    const publisher = files.find((file) => file.path === '.dmtools/scripts/gitlab-factory-publish-review.sh');
    assert.ok(publisher, 'GitLab setup should generate the review publisher');
    assert.match(publisher.content, /merge_requests\/\$mr_iid\/notes/);
    assert.match(publisher.content, /merge_requests\/\$mr_iid\/discussions/);
    assert.match(publisher.content, /diff_refs/);
    assert.match(publisher.content, /inlineComments/);
    for (const path of [
      '.dmtools/runners/fa-bug-dev.json',
      '.dmtools/runners/fa-story-dev.json',
      '.dmtools/runners/fa-rework.json',
      '.dmtools/runners/fa-review.json',
    ]) {
      const runner = files.find((file) => file.path === path);
      assert.ok(runner, `GitLab runner should include ${path}`);
    }
    const pipeline = files.find((file) => file.path === '.gitlab-ci.yml')!.content;
    assert.match(pipeline, /apt-get install -y --no-install-recommends curl git jq unzip/);
    assert.match(pipeline, /setup\/_common\.sh/);
    assert.match(pipeline, /setup\/fa\.sh/);
    assert.match(pipeline, /FA_INSTALL_DIR="\$HOME\/\.local\/bin" bash/);
    assert.match(pipeline, /export PATH="\$HOME\/\.local\/bin:\$PATH"/);
    assert.match(pipeline, /fa --version/);
    assert.match(
      pipeline,
      /DMTOOLS_PACK_REGISTRY:\n    value: https:\/\/github\.com\/IstiN\/dmtools-agents\/releases\/latest\/download/,
    );
    for (const job of [
      'poll-assigned-issues:',
      'ai-teammate:',
      'review-merge-request:',
      'rework-merge-request:',
      'merge-approved-merge-request:',
    ]) {
      assert.ok(pipeline.includes(job), `GitLab pipeline should include ${job}`);
    }
    assert.match(
      pipeline,
      /review-merge-request:[\s\S]*?script:\n    - \|[\s\S]*?dmtools run \.dmtools\/runners\/fa-review\.json/,
    );
    assert.match(
      pipeline,
      /dmtools run \.dmtools\/runners\/fa-review\.json --inputTicketId "\$CI_MERGE_REQUEST_IID"\s+bash \.dmtools\/scripts\/gitlab-factory-publish-review\.sh "\$CI_MERGE_REQUEST_IID"/,
    );
    assert.match(
      pipeline,
      /rework-merge-request:[\s\S]*?script:\n    - \|\n      bash \.dmtools\/scripts\/gitlab-factory-rework\.sh "\$CI_MERGE_REQUEST_IID"/,
    );
    assert.match(pipeline, /CI_PIPELINE_SOURCE == "merge_request_event"/);
    assert.match(pipeline, /CI_PIPELINE_SOURCE == "trigger" && \$DMTOOLS_FACTORY_TRIGGER == "issue_webhook"/);
    assert.match(pipeline, /poll-assigned-issues:[\s\S]*?rules:\n    - if: '\$CI_PIPELINE_SOURCE == "trigger"/);
    assert.doesNotMatch(pipeline, /CI_PIPELINE_SOURCE == "schedule"/);
    const qualityFiles = renderGitlabFiles(validConfig({ qualityPreset: 'crap4js' }), gitlabTemplates);
    const qualityPipeline = qualityFiles.find((file) => file.path === '.gitlab-ci.yml')!.content;
    const quality = parse(qualityFiles.find((file) => file.path === GITLAB_QUALITY_FILE)!.content)['dmtools-quality'];
    assert.match(qualityPipeline, /  - quality/);
    assert.match(qualityPipeline, new RegExp(`local: ${GITLAB_QUALITY_FILE.replaceAll('.', '\\.')}`));
    assert.equal(quality.image, 'node:22');
    assert.equal(quality.extends, '.factory-quality-crap4js');
    assert.equal(quality.script, undefined);
    const poller = files.find((file) => file.path === '.dmtools/scripts/gitlab-factory-poll-issues.sh')!.content;
    assert.match(poller, /assignees.*username == \$machine/);
    assert.match(poller, /agent:dev/);
    assert.match(poller, /agent:review/);
    assert.match(poller, /agent:rework/);
    assert.match(poller, /all\(\. != "agent:skip" and \. != "blocked"\)/);
    assert.match(poller, /"status:In Development", "status:In Review", "status:In Rework", "ai_developed", "ai_pr_reviewed"/);
    assert.match(poller, /in progress\|_wip\|rework-round-/);
    assert.match(poller, /status:In\\ Development/);
    assert.match(poller, /status:In\\ Review/);
    assert.match(poller, /status:In\\ Rework/);
    assert.match(poller, /in\\ progress/);
    assert.match(poller, /TRIGGER_PAYLOAD:\?GitLab issue webhook payload is required/);
    assert.match(poller, /changes\.labels\.current/);
    assert.match(poller, /changes\.labels\.previous/);
    assert.match(poller, /\$previous \| index\(\$label\)\) == null/);
    assert.match(poller, /no labels were added to issue/);
    assert.match(poller, /--argjson webhook_issue_iid/);
    assert.match(poller, /if \[\[ -n "\$webhook_issue_iid" \]\]; then\s+exit 0\s+fi/);
    assert.match(
      poller,
      /any\(\. == "agent:review"\)[\s\S]*?any\(\. == "agent:rework"\)[\s\S]*?all\(\. != "status:In Rework"\)/,
      'explicit review and rework labels should bypass development status filters',
    );
    assert.match(poller, /agent:review,\*\) config='.dmtools\/runners\/fa-review\.json'; trigger='agent:review'/);
    assert.match(poller, /author\.username == \$machine\s+and \(\(\.labels \/\/ \[\]\) \| any\(\. == "pr_approved"\)\)/);
    assert.match(poller, /\(\.labels \/\/ \[\]\) \| all\(\. != "blocked"\)/);
    assert.match(poller, /run_agent "\$config" --inputTicketId "\$iid"/);
    assert.match(poller, /dmtools run "\$@" 2>&1 \| tee "\$output_file"/);
    assert.match(poller, /PIPESTATUS\[@\]/);
    assert.match(poller, /Agent completed with exit code: \[1-9\]/);
    assert.match(poller, /if \[ "\$trigger" != 'agent:review' \]; then\s+base_sha=\$\(git rev-parse HEAD\)\s+fi/);
    assert.match(poller, /if \[ "\$trigger" = 'agent:review' \]; then\s+clear_review_outputs\s+fi/);
    assert.match(poller, /run_agent "\$config" --inputTicketId "\$iid"/);
    assert.match(
      poller,
      /elif \[ "\$trigger" != 'agent:review' \]; then\s+run_agent "\$config" --inputTicketId "\$iid"\s+publish_issue_changes "\$iid" "\$base_sha"\s+else\s+run_agent "\$config" --inputTicketId "\$iid"\s+related_merge_requests=/,
      'only development should create a branch/MR; review and rework use existing MRs',
    );
    assert.match(poller, /if \[ "\$trigger" = 'agent:review' \]; then\s+result_label='ai_pr_reviewed'/);
    assert.match(poller, /issues\/\$iid\/related_merge_requests/);
    assert.match(poller, /bash \.dmtools\/scripts\/gitlab-factory-publish-review\.sh "\$mr_iid"/);
    assert.match(poller, /leaving issue\/MR labels unchanged/);
    assert.match(poller, /git switch -c "\$branch"/);
    assert.match(poller, /git -c credential\.helper= -c credential\.helper=.* push --porcelain/);
    assert.match(poller, /\[gitlab-api\] request failed method=\$method url=\$url curl_exit=\$curl_status http_status=\$http_status/);
    assert.match(poller, /\[gitlab-api\] request failed method=\$method url=\$url http_status=\$http_status/);
    assert.match(poller, /error response \(max 2000 chars\)/);
    assert.match(poller, /message\/\/"\$GITLAB_TOKEN"\/\[REDACTED\]/);
    assert.match(poller, /GET "\$CI_API_V4_URL\/user"/);
    assert.match(poller, /git_remote_url="https:\/\/\$git_username@\$\{remote_url#https:\/\/\}"/);
    assert.match(poller, /credential_helper=\$\(mktemp\)/);
    assert.match(poller, /printf 'username=%s\\npassword=%s\\n\\n'/);
    assert.match(poller, /push --porcelain/);
    assert.doesNotMatch(poller, /GIT_TRACE_CURL|GIT_TRACE=|log_git_trace/);
    assert.match(poller, /Pushed branch \$branch to GitLab/);
    assert.match(poller, /\[poller-error\] line=%s exit=%s issue=%s pipeline=%s/);
    assert.match(poller, /branch protection/);
    assert.match(poller, /projects\/\$CI_PROJECT_ID\/merge_requests/);
    assert.match(poller, /Created GitLab merge request:/);
    const lifecycleFiles = renderGitlabFiles(validConfig({ gitlabAutoLifecycle: true }), gitlabTemplates);
    const reviewRunner = JSON.parse(lifecycleFiles.find((file) => file.path === '.dmtools/runners/fa-review.json')!.content);
    const reviewPrompt = reviewRunner.params.cliPrompts.join('\n');
    assert.match(reviewPrompt, /Write all review artifacts only under its outputs\/ directory/);
    assert.match(reviewPrompt, /Treat DMTOOLS_REVIEW_CONTEXT as read-only input/);
    assert.ok(
      poller.indexOf('publish_issue_changes "$iid" "$base_sha"') <
        poller.indexOf('add_labels=$result_label'),
      'GitLab issues must only be marked developed after their changes are pushed and an MR is created',
    );
    const gitlabToken = requiredSecrets(cfg, 'gitlab')[0];
    assert.equal(gitlabToken.name, 'GITLAB_TOKEN');
    assert.match(gitlabToken.hint, /api and write_repository scopes/);
    assert.match(gitlabToken.hint, /Developer or higher access/);
  });

  it('ignores a non-empty-directory cleanup failure only after successful agent completion', () => {
    const poller = renderGitlabFiles(validConfig({ gitlabAutoLifecycle: true }), gitlabTemplates)
      .find((file) => file.path === '.dmtools/scripts/gitlab-factory-poll-issues.sh')!.content;
    const runAgent = poller.match(/run_agent\(\) \{[\s\S]*?\n\}/)?.[0];
    assert.ok(runAgent, 'rendered poller should contain run_agent');

    const runWithOutput = (completion: string) => [
      'set -Eeuo pipefail',
      runAgent,
      `dmtools() { printf '%s\\n' '${completion}' "rmdir: failed to remove '/tmp/context': Directory not empty"; return 1; }`,
      'run_agent review.json',
    ].join('\n');
    const recovered = spawnSync('bash', ['-c', runWithOutput('Agent completed with exit code: 0')], { encoding: 'utf8' });
    assert.equal(recovered.status, 0, recovered.stderr);
    assert.match(recovered.stderr, /Ignoring temporary-directory cleanup failure/);

    const failedAgent = spawnSync('bash', ['-c', runWithOutput('Agent completed with exit code: 1')], { encoding: 'utf8' });
    assert.notEqual(failedAgent.status, 0);
  });

  it('replaces a truncated trigger token instead of configuring a webhook that returns 404', async () => {
    const origFetch = globalThis.fetch;
    const calls: { url: string; method: string; body?: Record<string, unknown> }[] = [];
    globalThis.fetch = (async (input, init) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      const body = init?.body instanceof URLSearchParams
        ? Object.fromEntries(init.body)
        : init?.body ? JSON.parse(String(init.body)) : undefined;
      calls.push({ url, method, body });
      if (url.includes('/triggers?')) {
        return Response.json([{ id: 21, token: 'abcd', description: 'DMTools factory issue webhook' }]);
      }
      if (url.endsWith('/triggers') && method === 'POST') {
        return Response.json({ id: 22, token: 'full-trigger-token', description: 'DMTools factory issue webhook' });
      }
      if (url.includes('/hooks?')) {
        return Response.json([{
          id: 34,
          url: 'https://gitlab.example.com/api/v4/projects/team%2Fapp/trigger/pipeline?token=abcd&ref=main&variables%5BDMTOOLS_FACTORY_TRIGGER%5D=issue_webhook',
        }]);
      }
      if (url.endsWith('/hooks/34') && method === 'PUT') return Response.json({ id: 34 });
      if (url.endsWith('/triggers/21') && method === 'DELETE') return new Response(null, { status: 204 });
      throw new Error(`Unexpected request: ${method} ${url}`);
    }) as typeof fetch;
    try {
      await ensureGitlabIssueEventWebhook('setup-token', 'team/app', 'https://gitlab.example.com', 'main');
      assert.equal(calls.filter((call) => call.url.endsWith('/triggers') && call.method === 'POST').length, 1);
      const updated = calls.find((call) => call.url.endsWith('/hooks/34') && call.method === 'PUT');
      assert.equal(new URL(String(updated?.body?.url)).searchParams.get('token'), 'full-trigger-token');
      assert.ok(calls.some((call) => call.url.endsWith('/triggers/21') && call.method === 'DELETE'));

      calls.length = 0;
      globalThis.fetch = (async (input) => {
        const url = String(input);
        calls.push({ url, method: 'GET' });
        return url.includes('/triggers?')
          ? Response.json([])
          : Response.json({ id: 22, token: 'abcd', description: 'DMTools factory issue webhook' });
      }) as typeof fetch;
      await assert.rejects(
        ensureGitlabIssueEventWebhook('setup-token', 'team/app', 'https://gitlab.example.com', 'main'),
        /did not return the factory webhook trigger token/,
      );
      assert.ok(calls.every((call) => !call.url.includes('/hooks')));
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('creates and updates a managed GitLab issue-event webhook idempotently', async () => {
    const origFetch = globalThis.fetch;
    const calls: { url: string; method: string; body?: Record<string, unknown> }[] = [];
    let triggerCreated = false;
    let hookCreated = false;
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      const body = init?.body
        ? init.body instanceof URLSearchParams
          ? Object.fromEntries(init.body)
          : JSON.parse(String(init.body))
        : undefined;
      calls.push({ url, method, body });
      if (url.includes('/triggers?')) {
        return new Response(
          JSON.stringify(
            triggerCreated
              ? [{ id: 21, token: 'trigger-secret', description: 'DMTools factory issue webhook' }]
              : [],
          ),
          { status: 200 },
        );
      }
      if (url.endsWith('/triggers') && method === 'POST') {
        triggerCreated = true;
        return new Response(
          JSON.stringify({ id: 21, token: 'trigger-secret', description: 'DMTools factory issue webhook' }),
          { status: 201 },
        );
      }
      if (url.includes('/hooks?')) {
        const hooks = hookCreated
          ? [{ id: 34, url: 'https://gitlab.example.com/api/v4/projects/1/trigger/pipeline?variables%5BDMTOOLS_FACTORY_TRIGGER%5D=issue_webhook' }]
          : [];
        return new Response(JSON.stringify(hooks), { status: 200 });
      }
      if (url.endsWith('/hooks') && method === 'POST') {
        hookCreated = true;
        return new Response(JSON.stringify({ id: 34 }), { status: 201 });
      }
      if (url.endsWith('/hooks/34') && method === 'PUT') {
        return new Response(JSON.stringify({ id: 34 }), { status: 200 });
      }
      return new Response('unexpected request', { status: 500 });
    }) as typeof fetch;

    try {
      const logs: string[] = [];
      await ensureGitlabIssueEventWebhook(
        'glpat_test-token-123456789',
        'team/app',
        'https://gitlab.example.com',
        'main',
        (message) => logs.push(message),
      );
      await ensureGitlabIssueEventWebhook(
        'glpat_test-token-123456789',
        'team/app',
        'https://gitlab.example.com',
        'main',
        (message) => logs.push(message),
      );
      const created = calls.find((call) => call.url.endsWith('/hooks') && call.method === 'POST');
      const updated = calls.find((call) => call.url.endsWith('/hooks/34') && call.method === 'PUT');
      assert.equal(calls.filter((call) => call.url.endsWith('/triggers') && call.method === 'POST').length, 1);
      assert.equal(
        calls.find((call) => call.url.endsWith('/triggers') && call.method === 'POST')?.body?.description,
        'DMTools factory issue webhook',
      );
      assert.equal(new URL(String(created?.body?.url)).searchParams.get('token'), 'trigger-secret');
      assert.equal(new URL(String(created?.body?.url)).searchParams.get('ref'), 'main');
      assert.equal(
        new URL(String(created?.body?.url)).searchParams.get('variables[DMTOOLS_FACTORY_TRIGGER]'),
        'issue_webhook',
      );
      assert.equal(created?.body?.issues_events, true);
      assert.equal(created?.body?.push_events, false);
      assert.equal(created?.body?.enable_ssl_verification, true);
      assert.deepEqual(updated?.body, created?.body);
      assert.doesNotMatch(logs.join('\n'), /trigger-secret/);
      assert.deepEqual(logs, [
        'GitLab Issue-event webhook created for main',
        'GitLab Issue-event webhook updated for main',
      ]);
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('removes only factory-managed GitLab webhook resources', async () => {
    const origFetch = globalThis.fetch;
    const calls: { url: string; method: string }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      calls.push({ url, method });
      if (url.includes('/hooks?')) {
        return new Response(
          JSON.stringify([
            {
              id: 34,
              url: 'https://gitlab.example.com/api/v4/projects/1/trigger/pipeline?variables%5BDMTOOLS_FACTORY_TRIGGER%5D=issue_webhook',
            },
            { id: 35, url: 'https://example.com/other-hook' },
          ]),
          { status: 200 },
        );
      }
      if (url.includes('/triggers?')) {
        return new Response(
          JSON.stringify([
            { id: 21, token: 'trigger-secret', description: 'DMTools factory issue webhook' },
            { id: 22, token: 'other-secret', description: 'Other trigger' },
          ]),
          { status: 200 },
        );
      }
      if (method === 'DELETE') return new Response(null, { status: 204 });
      return new Response('unexpected request', { status: 500 });
    }) as typeof fetch;

    try {
      const logs: string[] = [];
      await removeGitlabIssueEventWebhook(
        'glpat_test-token-123456789',
        'team/app',
        'https://gitlab.example.com',
        (message) => logs.push(message),
      );
      assert.deepEqual(
        calls.filter((call) => call.method === 'DELETE').map((call) => call.url),
        [
          'https://gitlab.example.com/api/v4/projects/team%2Fapp/hooks/34',
          'https://gitlab.example.com/api/v4/projects/team%2Fapp/triggers/21',
        ],
      );
      assert.equal(logs.length, 1);
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('recreates existing GitLab secrets as masked and hidden and creates new ones that way', async () => {
    const origFetch = globalThis.fetch;
    const calls: { url: string; init?: RequestInit }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, init });
      if (url.endsWith('/version')) return new Response(JSON.stringify({ version: '17.5.0' }), { status: 200 });
      if (url.includes('/variables?')) {
        return new Response(JSON.stringify([{ key: 'EXISTING', masked: true, hidden: false }]), { status: 200 });
      }
      if (init?.method === 'DELETE') return new Response(null, { status: 204 });
      return new Response(JSON.stringify({ key: 'NEW_SECRET' }), { status: init?.method === 'PUT' ? 200 : 201 });
    }) as typeof fetch;

    try {
      await putGitlabVariables(
        'glpat_test-token-123456789',
        'team/app',
        'https://gitlab.example.com/prefix',
        {
          EXISTING: 'oldSecretValue123',
          NEW_SECRET: 'newSecretValue456',
        },
      );
      assert.equal(calls[2].init?.method, 'DELETE');
      assert.equal(calls[3].init?.method, 'POST');
      assert.equal(JSON.parse(String(calls[3].init?.body)).masked, true);
      assert.equal(JSON.parse(String(calls[3].init?.body)).masked_and_hidden, true);
      assert.equal(calls[4].init?.method, 'POST');
      assert.equal(JSON.parse(String(calls[4].init?.body)).masked_and_hidden, true);
      assert.equal(calls.length, 5);
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('updates already hidden GitLab secrets without trying to change their hidden setting', async () => {
    const origFetch = globalThis.fetch;
    const calls: { url: string; init?: RequestInit }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, init });
      if (url.endsWith('/version')) return new Response(JSON.stringify({ version: '17.5.0' }), { status: 200 });
      if (url.includes('/variables?')) {
        return new Response(JSON.stringify([{ key: 'HIDDEN_SECRET', masked: true, hidden: true }]), { status: 200 });
      }
      return new Response(JSON.stringify({ key: 'HIDDEN_SECRET', masked: true, hidden: true }), { status: 200 });
    }) as typeof fetch;

    try {
      await putGitlabVariables(
        'glpat_test-token-123456789',
        'team/app',
        'https://gitlab.example.com',
        { HIDDEN_SECRET: 'updatedSecretValue123' },
      );
      assert.equal(calls[2].init?.method, 'PUT');
      const update = JSON.parse(String(calls[2].init?.body));
      assert.equal(update.masked, true);
      assert.equal('masked_and_hidden' in update, false);
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('rejects GitLab secret values that cannot be masked and hidden', async () => {
    await assert.rejects(
      putGitlabVariables(
        'glpat_test-token-123456789',
        'team/app',
        'https://gitlab.example.com',
        { MULTILINE_SECRET: 'line one\nline two' },
      ),
      /must be a single line to be masked and hidden/,
    );
  });

  it('does not alter project variables when GitLab is older than 17.4', async () => {
    const origFetch = globalThis.fetch;
    const calls: string[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL) => {
      const url = String(input);
      calls.push(url);
      return new Response(JSON.stringify({ version: '17.3.8' }), { status: 200 });
    }) as typeof fetch;

    try {
      await assert.rejects(
        putGitlabVariables(
          'glpat_test-token-123456789',
          'team/app',
          'https://gitlab.example.com',
          { GITLAB_TOKEN: 'glpat_secretvalue123' },
        ),
        /require GitLab 17\.4 or newer/,
      );
      assert.deepEqual(calls, ['https://gitlab.example.com/api/v4/version']);
    } finally {
      globalThis.fetch = origFetch;
    }
  });

  it('commits the machine SM, teammate, and runner setup without fetching templates', async () => {
      const origFetch = globalThis.fetch;
      const calls: { url: string; init?: RequestInit }[] = [];
      globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        calls.push({ url, init });
        if (url.endsWith('/projects/team%2Fapp')) {
          return new Response(JSON.stringify({ default_branch: 'main' }), { status: 200 });
        }
        if (url.endsWith('/repository/branches/main')) {
          return Response.json({ commit: { id: gitlabRevision } });
        }
        if (url.endsWith('/merge_requests')) {
          return new Response(JSON.stringify({ web_url: 'https://gitlab.example.com/team/app/-/merge_requests/1' }), { status: 201 });
        }
        if (url.includes('/repository/files/')) {
          return new Response(JSON.stringify({ message: '404 File Not Found' }), { status: 404 });
        }
        return new Response(JSON.stringify({ id: 1 }), { status: 201 });
      }) as typeof fetch;

      try {
        const mrUrl = await createGitlabMergeRequest(
          'glpat_test-token-123456789',
          'team/app',
          'https://gitlab.example.com',
          validConfig({ repo: 'team/app', baseBranch: 'main', ciEnabled: false }),
          () => {},
        );
        assert.equal(mrUrl, 'https://gitlab.example.com/team/app/-/merge_requests/1');
        const commit = calls.find((call) => call.url.endsWith('/repository/commits'));
        const actions = JSON.parse(String(commit?.init?.body)).actions as { file_path: string; content: string }[];
        assert.deepEqual(
          actions.map((file) => file.file_path),
          renderGitlabMachineSmFiles(validConfig({ repo: 'team/app', baseBranch: 'main', ciEnabled: false }), 'https://gitlab.example.com')
            .map((file) => file.path),
        );
        assert.deepEqual(
          actions.map(({ file_path, content }) => ({ path: file_path, content })),
          renderGitlabMachineSmFiles(validConfig({ repo: 'team/app', baseBranch: 'main', ciEnabled: false }), 'https://gitlab.example.com')
            .map(({ path, content }) => ({ path, content })),
        );
        const storyRunner = JSON.parse(
          actions.find((file) => file.file_path === '.dmtools/runners/fa-story-dev.json')!.content,
        );
        assert.equal(storyRunner.params.envVariables.GITLAB_BASE_PATH, 'https://gitlab.example.com');
        const mergeRequest = calls.find((call) => call.url.endsWith('/merge_requests'));
        assert.ok(mergeRequest);
        assert.match(JSON.parse(String(mergeRequest.init?.body)).description, /shared parent workflows/);
        assert.equal(calls.filter((call) => call.url.startsWith('https://raw.githubusercontent.com/')).length, 0);
      } finally {
        globalThis.fetch = origFetch;
      }
  });
});

describe('Issue #749 — agents repository link', () => {
  it('points /agents/ index page at AGENTS_REPO (IstiN/dmtools-agents) and not broken epam/dm.ai/tree/main/agents', () => {
    const contentTs = readFileSync(resolve(here, '../src/data/content.ts'), 'utf8');
    assert.match(contentTs, /export const AGENTS_REPO\s*=\s*'https:\/\/github\.com\/IstiN\/dmtools-agents'/);
    const indexAstro = readFileSync(resolve(here, '../src/pages/agents/index.astro'), 'utf8');
    assert.ok(indexAstro.includes('href={AGENTS_REPO}'), 'agents/index.astro should link to AGENTS_REPO');
    assert.ok(!indexAstro.includes('https://github.com/epam/dm.ai/tree/main/agents'), 'must not contain broken submodule tree URL');
  });
});

describe('Issue #750 — http and https base URLs in provider config', () => {
  it('accepts http:// base URLs for custom / local OpenAI-compatible providers', () => {
    const cfg = validConfig({
      providers: {
        mode: 'default',
        entries: [{ preset: 'custom', model: 'qwen-coder', baseUrl: 'http://localhost:11434/v1', keyEnv: 'CUSTOM_API_KEY' }],
        reviewSeparate: false,
        reviewEntries: [],
      },
    });
    const errors = validate(cfg);
    assert.equal(errors.providers, undefined);
  });

  it('accepts https:// base URLs', () => {
    const cfg = validConfig({
      providers: {
        mode: 'default',
        entries: [{ preset: 'custom', model: 'gpt-4o', baseUrl: 'https://my-proxy.internal/v1', keyEnv: 'CUSTOM_API_KEY' }],
        reviewSeparate: false,
        reviewEntries: [],
      },
    });
    const errors = validate(cfg);
    assert.equal(errors.providers, undefined);
  });

  it('rejects base URLs without http:// or https://', () => {
    const cfg = validConfig({
      providers: {
        mode: 'default',
        entries: [{ preset: 'custom', model: 'gpt-4o', baseUrl: 'ftp://my-proxy.internal/v1', keyEnv: 'CUSTOM_API_KEY' }],
        reviewSeparate: false,
        reviewEntries: [],
      },
    });
    const errors = validate(cfg);
    assert.equal(errors.providers, 'Base URL must start with http:// or https://');
  });
});

describe('Issue #752 — custom self-hosted runner label across all workflows', () => {
  it('propagates custom runner label to sm-kicker.yml, ai-teammate.yml (including dedupe), machine-sm.yml, machine-merge.yml, and merge-trigger.yml', () => {
    const customRunner = 'my-corp-self-hosted';
    const cfg = validConfig({ runner: customRunner });
    const files = renderFiles(cfg);

    const byPath = Object.fromEntries(files.map((f) => [f.path, f.content]));

    // sm-kicker.yml passes runner: my-corp-self-hosted
    assert.match(byPath['.github/workflows/sm-kicker.yml'], /runner:\s*my-corp-self-hosted/);
    assert.doesNotMatch(byPath['.github/workflows/sm-kicker.yml'], /ubuntu-slim/);

    // ai-teammate.yml uses my-corp-self-hosted on both dedupe and teammate jobs
    assert.match(byPath['.github/workflows/ai-teammate.yml'], /runs-on:\s*my-corp-self-hosted/);
    assert.match(byPath['.github/workflows/ai-teammate.yml'], /runner:\s*my-corp-self-hosted/);
    assert.doesNotMatch(byPath['.github/workflows/ai-teammate.yml'], /runs-on:\s*ubuntu-slim/);

    // machine-sm.yml, machine-merge.yml, merge-trigger.yml
    assert.match(byPath['.github/workflows/machine-sm.yml'], /runner:\s*my-corp-self-hosted/);
    assert.match(byPath['.github/workflows/machine-merge.yml'], /runner:\s*my-corp-self-hosted/);
    assert.match(byPath['.github/workflows/merge-trigger.yml'], /runner:\s*my-corp-self-hosted/);
  });
});

describe('Issue #747 (a) — Factory without default quality check workflow', () => {
  it('validates cleanly when ciEnabled is false even if ciFile, ciName, and checks are empty', () => {
    const cfg = validConfig({
      ciEnabled: false,
      ciFile: '',
      ciName: '',
      checks: [],
    });
    assert.equal(isCiEnabled(cfg), false);
    const errors = validate(cfg);
    assert.deepEqual(errors, {});
  });

  it('omits workflow_run triggers and sets empty validation-checks when ciEnabled is false', () => {
    const cfg = validConfig({
      ciEnabled: false,
      ciFile: '',
      ciName: '',
      checks: [],
    });
    const files = renderFiles(cfg);
    const byPath = Object.fromEntries(files.map((f) => [f.path, f.content]));

    assert.doesNotMatch(byPath['.github/workflows/machine-merge.yml'], /workflow_run:/);
    assert.doesNotMatch(byPath['.github/workflows/merge-trigger.yml'], /workflow_run:/);
    assert.doesNotMatch(byPath['.github/workflows/sm-kicker.yml'], /workflow_run:/);

    assert.match(byPath['.github/workflows/machine-sm.yml'], /validation-checks:\s*'\[\]'/);
    assert.match(byPath['.github/workflows/machine-sm.yml'], /ci-workflow:\s*''/);
    assert.match(byPath['.github/workflows/machine-merge.yml'], /ci_workflow:\s*''/);
    assert.match(byPath['.github/workflows/sm-kicker.yml'], /ci_workflow:\s*''/);
    assert.match(byPath['.github/workflows/sm-kicker.yml'], /required_contexts:\s*''/);

    const body = prBody(cfg);
    assert.match(body, /No CI workflow configured/);
  });
});

describe('Issue #747 (b) — Create new repository for Greenfield', () => {
  const origFetch = globalThis.fetch;

  afterEach(() => {
    globalThis.fetch = origFetch;
  });

  it('creates a user repository via POST /user/repos when owner matches authenticated login', async () => {
    const calls: { url: string; init?: RequestInit }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, init });
      return new Response(JSON.stringify({ full_name: 'alice/greenfield-app', default_branch: 'main' }), { status: 201 });
    }) as typeof fetch;

    const logs: string[] = [];
    const res = await createRepo('ghp_testtoken123456789012345', 'alice/greenfield-app', true, 'Alice', (m) => logs.push(m));
    assert.equal(res.full_name, 'alice/greenfield-app');
    assert.equal(res.default_branch, 'main');
    assert.equal(calls.length, 1);
    assert.equal(calls[0].url, 'https://api.github.com/user/repos');
    assert.deepEqual(JSON.parse(String(calls[0].init?.body)), {
      name: 'greenfield-app',
      private: true,
      auto_init: true,
    });
    assert.ok(logs.some((l) => l.includes('created alice/greenfield-app')));
  });

  it('creates an organization repository via POST /orgs/{org}/repos when owner differs from user login', async () => {
    const calls: { url: string; init?: RequestInit }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, init });
      return new Response(JSON.stringify({ full_name: 'my-org/new-service', default_branch: 'main' }), { status: 201 });
    }) as typeof fetch;

    const res = await createRepo('ghp_testtoken123456789012345', 'my-org/new-service', false, 'alice');
    assert.equal(res.full_name, 'my-org/new-service');
    assert.equal(calls.length, 1);
    assert.equal(calls[0].url, 'https://api.github.com/orgs/my-org/repos');
    assert.deepEqual(JSON.parse(String(calls[0].init?.body)), {
      name: 'new-service',
      private: false,
      auto_init: true,
    });
  });
});

describe('Issue #747 (c) — Default crap4* quality workflows for specific tech stacks', () => {
  it('exposes presets for JS/TS, Dart/Flutter, Java, Python, and Go with expected repositories', () => {
    const ids = QUALITY_PRESETS.map((p) => p.id);
    assert.deepEqual(ids, ['crap4js', 'crap4dart', 'crap4java', 'crap4py', 'crap4go']);
    const urls = Object.fromEntries(QUALITY_PRESETS.map((p) => [p.id, p.repoUrl]));
    assert.equal(urls.crap4js, 'https://github.com/IstiN/crap4js');
    assert.equal(urls.crap4dart, 'https://github.com/IstiN/crap4dart');
    assert.equal(urls.crap4java, 'https://github.com/IstiN/crap4java');
    assert.equal(urls.crap4py, 'https://github.com/vabhzw17eg2qu4m9-bit/crap4py');
    assert.equal(urls.crap4go, 'https://github.com/vabhzw17eg2qu4m9-bit/crap4go');
    assert.ok(TOOLCHAINS.some((t) => t.id === 'go'));
  });

  for (const preset of QUALITY_PRESETS) {
    it(`renders .github/workflows/quality.yml for ${preset.id} and wires runner & workflow_dispatch`, () => {
      const cfg = validConfig({
        ciEnabled: true,
        qualityPreset: preset.id,
        ciFile: 'quality.yml',
        ciName: 'Quality',
        checks: ['quality'],
        runner: 'custom-runner-x',
      });
      const wf = renderQualityWorkflow(cfg);
      assert.ok(wf, `expected quality workflow for ${preset.id}`);
      assert.match(wf!, /name:\s*Quality/);
      assert.match(wf!, /workflow_dispatch:/);
      assert.match(wf!, /runs-on:\s*custom-runner-x/);
      assert.ok(wf!.includes(preset.id), `workflow should invoke ${preset.id}`);

      const files = renderFiles(cfg);
      const qualityFile = files.find((f) => f.path === '.github/workflows/quality.yml');
      assert.ok(qualityFile, 'renderFiles should include .github/workflows/quality.yml');

      const smFile = files.find((f) => f.path === '.github/workflows/machine-sm.yml')!;
      assert.match(smFile.content, /ci-workflow:\s*'quality\.yml'/);
      assert.match(smFile.content, /validation-checks:\s*'\["quality"\]'/);

      const body = prBody(cfg);
      assert.match(body, new RegExp(`Generated \`quality\\.yml\` \\(${preset.id}\\)`));
    });
  }
});

describe('Issue #757 — Create required labels automatically / on demand', () => {
  const origFetch = globalThis.fetch;

  afterEach(() => {
    globalThis.fetch = origFetch;
  });

  it('FACTORY_LABELS contains all required factory labels', () => {
    const names = FACTORY_LABELS.map((l) => l.name);
    assert.deepEqual(names, [
      'agent:dev',
      'agent:review',
      'agent:rework',
      'agent:skip',
      'ai_developed',
      'ai_validating',
      'ai_validated',
      'ai_pr_reviewed',
      'pr_approved',
      'validation_failed',
      'blocked',
      'needs-human',
    ]);
    for (const l of FACTORY_LABELS) {
      assert.match(l.color, /^[0-9a-f]{6}$/i);
      assert.ok(l.description.length > 0);
    }
  });

  it('ensureLabels fetches existing labels and only POSTs missing labels (case-insensitive)', async () => {
    const calls: { url: string; method: string; body?: unknown }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      const body = init?.body ? JSON.parse(String(init.body)) : undefined;
      calls.push({ url, method, body });
      if (method === 'GET' && url === 'https://api.github.com/repos/acme/demo/labels?per_page=100') {
        return new Response(
          JSON.stringify([
            { name: 'AGENT:DEV' },
            { name: 'blocked' },
            { name: 'bug' },
          ]),
          { status: 200 },
        );
      }
      if (method === 'POST' && url === 'https://api.github.com/repos/acme/demo/labels') {
        return new Response(JSON.stringify(body), { status: 201 });
      }
      return new Response('not found', { status: 404 });
    }) as typeof fetch;

    const logs: string[] = [];
    const res = await ensureLabels('ghp_testtoken123456789012345', 'acme/demo', (m) => logs.push(m));

    assert.deepEqual(res.existing, ['agent:dev', 'blocked']);
    assert.equal(res.created.length, FACTORY_LABELS.length - 2);
    assert.ok(!res.created.includes('agent:dev'));
    assert.ok(!res.created.includes('blocked'));
    assert.ok(res.created.includes('agent:review'));
    assert.ok(res.created.includes('needs-human'));

    const posts = calls.filter((c) => c.method === 'POST');
    assert.equal(posts.length, FACTORY_LABELS.length - 2);
    assert.ok(logs.some((l) => l.startsWith('labels created: ') && l.includes('agent:review')));
  });

  it('ensureLabels makes 0 POST requests when all required labels already exist', async () => {
    const calls: { url: string; method: string }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      calls.push({ url, method });
      return new Response(
        JSON.stringify(FACTORY_LABELS.map((l) => ({ name: l.name }))),
        { status: 200 },
      );
    }) as typeof fetch;

    const logs: string[] = [];
    const existingList = await listLabels('ghp_testtoken123456789012345', 'acme/demo');
    assert.equal(existingList.length, FACTORY_LABELS.length);

    calls.length = 0;
    const res = await ensureLabels('ghp_testtoken123456789012345', 'acme/demo', (m) => logs.push(m));
    assert.deepEqual(res.created, []);
    assert.equal(res.existing.length, FACTORY_LABELS.length);
    assert.equal(calls.filter((c) => c.method === 'POST').length, 0);
    assert.deepEqual(logs, ['labels: all required labels already exist']);
  });

  it('ensureGitlabLabels creates missing project labels with GitLab colors and descriptions', async () => {
    const calls: { url: string; method: string; body?: Record<string, string> }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      const body = init?.body ? JSON.parse(String(init.body)) : undefined;
      calls.push({ url, method, body });
      if (method === 'GET') {
        return new Response(JSON.stringify([{ name: 'AGENT:DEV' }, { name: 'bug' }]), { status: 200 });
      }
      if (method === 'POST') return new Response(JSON.stringify(body), { status: 201 });
      return new Response('not found', { status: 404 });
    }) as typeof fetch;

    const logs: string[] = [];
    const result = await ensureGitlabLabels(
      'glpat_testtoken123456789012345',
      'acme/demo',
      'https://gitlab.example.com/group',
      (message) => logs.push(message),
    );

    assert.deepEqual(result.existing, ['agent:dev']);
    assert.equal(result.created.length, FACTORY_LABELS.length - 1);
    const posts = calls.filter((call) => call.method === 'POST');
    assert.equal(posts.length, FACTORY_LABELS.length - 1);
    assert.deepEqual(posts[0].body, {
      name: 'agent:review',
      color: '#0e8a16',
      description: 'Trigger AI Teammate PR review leg',
    });
    assert.ok(calls.every((call) => call.url.startsWith('https://gitlab.example.com/group/api/v4/')));
    assert.ok(logs[0].startsWith('labels created: '));
  });

  it('listGitlabLabels paginates and ensureGitlabLabels skips existing labels', async () => {
    const calls: { url: string; method: string }[] = [];
    globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      calls.push({ url, method });
      if (new URL(url).searchParams.get('page') === '1') {
        return new Response(JSON.stringify(Array.from({ length: 100 }, (_, index) => ({ name: `label-${index}` }))), {
          status: 200,
        });
      }
      return new Response(JSON.stringify(FACTORY_LABELS.map((label) => ({ name: label.name }))), { status: 200 });
    }) as typeof fetch;

    const labels = await listGitlabLabels('glpat_testtoken123456789012345', 'acme/demo', 'https://gitlab.com');
    assert.equal(labels.length, 100 + FACTORY_LABELS.length);
    assert.ok(calls.some((call) => call.url.includes('page=2')));

    calls.length = 0;
    const result = await ensureGitlabLabels('glpat_testtoken123456789012345', 'acme/demo', 'https://gitlab.com');
    assert.deepEqual(result.created, []);
    assert.equal(result.existing.length, FACTORY_LABELS.length);
    assert.equal(calls.filter((call) => call.method === 'POST').length, 0);
  });

  it('prBody reflects label creation status (createLabels: true vs false)', () => {
    const bodyAuto = prBody(validConfig({ createLabels: true }));
    assert.match(
      bodyAuto,
      /- \[x\] Labels: agent:dev, agent:review, agent:rework, agent:skip, ai_developed, ai_validating, ai_validated, ai_pr_reviewed, pr_approved, validation_failed, blocked, needs-human \(auto-created during setup\)/,
    );

    const bodyManual = prBody(validConfig({ createLabels: false }));
    assert.match(
      bodyManual,
      /- \[ \] Labels: agent:dev, agent:review, agent:rework, agent:skip, ai_developed, ai_validating, ai_validated, ai_pr_reviewed, pr_approved, validation_failed, blocked, needs-human/,
    );
    assert.doesNotMatch(bodyManual, /auto-created during setup/);
  });
});

describe('Issue #758 — Quality workflow in an empty repository', () => {
  it('crap4py skips gracefully when no Python files or no tests are collected (pytest exit code 5) and when coverage.json is missing', () => {
    const wf = renderQualityWorkflow(validConfig({ ciEnabled: true, qualityPreset: 'crap4py' }))!;
    assert.match(wf, /No Python files found — skipping test and coverage execution\./);
    assert.match(wf, /if \[ \$rc -eq 5 \]; then/);
    assert.match(wf, /No tests collected \(pytest exit code 5\) — skipping coverage report and CRAP analysis\./);
    assert.match(wf, /if \[ ! -f coverage\.json \]; then/);
    assert.match(wf, /No coverage\.json found — skipping CRAP analysis\./);
  });

  it('crap4js avoids hard cache: npm failure and skips gracefully when package.json, tests, or coverage data are missing', () => {
    const wf = renderQualityWorkflow(validConfig({ ciEnabled: true, qualityPreset: 'crap4js' }))!;
    assert.doesNotMatch(wf, /cache:\s*npm/);
    assert.match(wf, /No package\.json found — skipping dependency install\./);
    assert.match(wf, /No tests configured or no package\.json found — skipping test and coverage execution\./);
    assert.match(wf, /if \[ ! -f coverage\/coverage-final\.json \]; then/);
    assert.match(wf, /No coverage data found — skipping CRAP analysis\./);
  });

  it('crap4dart skips gracefully when pubspec.yaml, test/*_test.dart, or coverage/lcov.info are missing', () => {
    const wf = renderQualityWorkflow(validConfig({ ciEnabled: true, qualityPreset: 'crap4dart' }))!;
    assert.match(wf, /if \[ ! -f pubspec\.yaml \]; then/);
    assert.match(wf, /No pubspec\.yaml found — skipping Dart quality checks\./);
    assert.match(wf, /No Dart tests found in test\/ — skipping test coverage and CRAP analysis\./);
    assert.match(wf, /if \[ ! -f coverage\/lcov\.info \]; then/);
    assert.match(wf, /No coverage\/lcov\.info found — skipping CRAP analysis\./);
  });

  it('crap4java skips gracefully when no Java build file or source files exist and isolates runner state (#875)', () => {
    const wf = renderQualityWorkflow(validConfig({ ciEnabled: true, qualityPreset: 'crap4java' }))!;
    assert.match(wf, /No Java build file or source files found — skipping Java build and CRAP analysis\./);
    assert.match(wf, /overwrite-settings: false/);
    assert.match(wf, /CRAP_DIR="\$RUNNER_TEMP\/crap4java"/);
    assert.doesNotMatch(wf, /\/tmp\/crap4java/);
  });

  it('crap4go skips gracefully when go.mod, Go sources, test files, or coverage.out are missing', () => {
    const wf = renderQualityWorkflow(validConfig({ ciEnabled: true, qualityPreset: 'crap4go' }))!;
    assert.match(wf, /No Go source files found — skipping format check\./);
    assert.match(wf, /No go\.mod or Go source files found — skipping Go test coverage and CRAP analysis\./);
    assert.match(wf, /No Go test files found — skipping coverage and CRAP analysis\./);
    assert.match(wf, /if \[ ! -f coverage\.out \]; then/);
    assert.match(wf, /No coverage\.out found — skipping CRAP analysis\./);
  });
});

describe('FA Universal Agent & Project Memory options', () => {
  it('defaults faUniversal and faMemory to true and generates .github/workflows/fa-universal.yml and .fah/config.yaml', () => {
    const cfg = validConfig();
    assert.equal(cfg.faUniversal, true);
    assert.equal(cfg.faMemory, true);
    assert.equal(isFaUniversalEnabled(cfg), true);
    assert.equal(isFaMemoryEnabled(cfg), true);

    const files = renderFiles(cfg);
    const byPath = Object.fromEntries(files.map((f) => [f.path, f.content]));

    assert.ok(byPath['.github/workflows/fa-universal.yml'], 'should generate fa-universal.yml');
    assert.match(byPath['.github/workflows/fa-universal.yml'], /uses:\s*IstiN\/dmtools-agentic-workflows\/\.github\/workflows\/fa-universal\.yml@main/);
    assert.match(byPath['.github/workflows/fa-universal.yml'], /persist_memory:\s*true/);
    assert.match(byPath['.github/workflows/fa-universal.yml'], /CUSTOM_PROVIDER_KEY1_NAME:\s*'COPILOT_GITHUB_TOKEN'/);
    assert.match(byPath['.github/workflows/fa-universal.yml'], /CUSTOM_PROVIDER_KEY1:\s*\$\{\{\s*secrets\.COPILOT_GITHUB_TOKEN\s*\}\}/);

    assert.ok(byPath['.fah/config.yaml'], 'should generate .fah/config.yaml');
    assert.equal(byPath['.fah/config.yaml'], 'memory:\n  projectPath: .fah/memory\n');

    const body = prBody(cfg);
    assert.match(body, /FA Universal Agent/);
    assert.match(body, /Project Memory/);
  });

  it('propagates custom runner label to fa-universal.yml', () => {
    const cfg = validConfig({ runner: 'my-corp-self-hosted' });
    const files = renderFiles(cfg);
    const byPath = Object.fromEntries(files.map((f) => [f.path, f.content]));
    assert.match(byPath['.github/workflows/fa-universal.yml'], /runner:\s*my-corp-self-hosted/);
  });

  it('omits fa-universal.yml when faUniversal is false and omits .fah/config.yaml when faMemory is false', () => {
    const cfg = validConfig({ faUniversal: false, faMemory: false });
    assert.equal(isFaUniversalEnabled(cfg), false);
    assert.equal(isFaMemoryEnabled(cfg), false);
    assert.equal(renderFahConfig(cfg), null);

    const files = renderFiles(cfg);
    const byPath = Object.fromEntries(files.map((f) => [f.path, f.content]));
    assert.equal(byPath['.github/workflows/fa-universal.yml'], undefined);
    assert.equal(byPath['.fah/config.yaml'], undefined);

    const body = prBody(cfg);
    assert.doesNotMatch(body, /FA Universal Agent/);
    assert.doesNotMatch(body, /Project Memory/);
  });

  it('sets persist_memory: false in fa-universal.yml when faUniversal is true and faMemory is false', () => {
    const cfg = validConfig({ faUniversal: true, faMemory: false });
    const files = renderFiles(cfg);
    const byPath = Object.fromEntries(files.map((f) => [f.path, f.content]));
    assert.ok(byPath['.github/workflows/fa-universal.yml']);
    assert.match(byPath['.github/workflows/fa-universal.yml'], /persist_memory:\s*false/);
    assert.equal(byPath['.fah/config.yaml'], undefined);
  });
});

describe('Setup via committed artifact (local mode)', () => {
  const ZIP_BYTES: Uint8Array<ArrayBuffer> = Uint8Array.from([0x50, 0x4b, 0x03, 0x04, 0x0a, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08]);
  const ASSET_NAME = 'factory-setup-20261217162736.zip';
  const PACK_AGENTS = ['bug_development', 'story_development', 'pr_review', 'pr_rework'] as const;
  const PACK_VERSIONS: Record<(typeof PACK_AGENTS)[number], string> = {
    bug_development: '0.1.416',
    story_development: '0.1.416',
    pr_review: '0.1.415',
    pr_rework: '0.1.415',
  };
  const RUNNER_PACK_PATHS: Array<[string, string]> = [
    ['.dmtools/runners/fa-bug-dev.json', `bug_development-${PACK_VERSIONS.bug_development}`],
    ['.dmtools/runners/fa-story-dev.json', `story_development-${PACK_VERSIONS.story_development}`],
    ['.dmtools/runners/fa-review.json', `pr_review-${PACK_VERSIONS.pr_review}`],
    ['.dmtools/runners/fa-rework.json', `pr_rework-${PACK_VERSIONS.pr_rework}`],
  ];
  const packBytes = (agent: string): Uint8Array<ArrayBuffer> =>
    Uint8Array.from([0x50, 0x4b, agent.length, ...Array.from(agent, (ch) => ch.charCodeAt(0))]);

  const toHex = async (bytes: Uint8Array<ArrayBuffer>): Promise<string> =>
    Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)), (b) => b.toString(16).padStart(2, '0')).join('');

  const artifact = async () => {
    const sha = await toHex(ZIP_BYTES);
    const packs = await Promise.all(PACK_AGENTS.map(async (agent) => ({
      agent,
      version: PACK_VERSIONS[agent],
      base64: Buffer.from(packBytes(agent)).toString('base64'),
      sidecar: `${await toHex(packBytes(agent))}  ${agent}-${PACK_VERSIONS[agent]}.zip\n`,
    })));
    return {
      name: ASSET_NAME,
      releaseTag: 'agents-rel-20261217-162739',
      size: ZIP_BYTES.byteLength,
      sha256: sha,
      sidecar: `${sha}  ${ASSET_NAME}\n`,
      base64: Buffer.from(ZIP_BYTES).toString('base64'),
      catalog: JSON.stringify(Object.fromEntries(PACK_AGENTS.map((a) => [a, PACK_VERSIONS[a]]))),
      packs,
    };
  };

  it('defaults setupArtifact to true, but local mode only engages once the artifact is fetched', async () => {
    const cfg = validConfig();
    assert.equal(cfg.setupArtifact, true);
    assert.equal(isSetupArtifactEnabled(cfg), false, 'no fetched zip yet — download mode (legacy shape)');
    assert.equal(isSetupArtifactEnabled({ ...cfg, setupArtifact: false, setupArtifactZip: await artifact() }), false);
    assert.equal(isSetupArtifactEnabled({ ...cfg, setupArtifactZip: await artifact() }), true);
  });

  it('ON: renderFiles adds .dmtools/factory-setup.zip (base64) + .sha256 sidecar, templates wire local mode', async () => {
    const cfg = validConfig({ setupArtifactZip: await artifact() });
    assert.equal(isSetupArtifactEnabled(cfg), true);
    const files = renderFiles(cfg);
    const zip = files.find((f) => f.path === SETUP_ARTIFACT_ZIP_PATH);
    const sidecar = files.find((f) => f.path === SETUP_ARTIFACT_SIDECAR_PATH);
    assert.ok(zip, 'setup zip must be generated');
    assert.equal(zip!.encoding, 'base64');
    assert.equal(zip!.content, (await artifact()).base64);
    assert.ok(sidecar, 'sidecar must be generated');
    assert.equal(sidecar!.encoding, undefined, 'sidecar stays a text file');
    assert.equal(sidecar!.content, `${await toHex(ZIP_BYTES)}  ${ASSET_NAME}\n`, 'sidecar keeps the ORIGINAL asset filename');

    const art = await artifact();
    for (const pack of art.packs) {
      const packZip = files.find((f) => f.path === `${SETUP_PACKS_DIR}/${pack.agent}-${pack.version}.zip`);
      const packSidecar = files.find((f) => f.path === `${SETUP_PACKS_DIR}/${pack.agent}-${pack.version}.zip.sha256`);
      assert.ok(packZip, `${pack.agent} pack zip must be generated`);
      assert.equal(packZip!.encoding, 'base64');
      assert.equal(packZip!.content, pack.base64);
      assert.ok(packSidecar, `${pack.agent} pack sidecar must be generated`);
      assert.equal(packSidecar!.content, pack.sidecar, 'pack sidecar keeps the original asset filename');
    }
    const catalogFile = files.find((f) => f.path === `${SETUP_PACKS_DIR}/catalog.json`);
    assert.ok(catalogFile, 'packs catalog.json must be generated');
    assert.equal(catalogFile!.content, art.catalog);

    for (const [runnerPath, packBase] of RUNNER_PACK_PATHS) {
      const runner = JSON.parse(files.find((f) => f.path === runnerPath)!.content);
      assert.equal(runner.parent.path, `${SETUP_PACKS_DIR}/${packBase}.zip`,
        `${runnerPath} resolves the committed pack zip (form 1)`);
      assert.ok(!JSON.stringify(runner).includes('@latest'), `${runnerPath} has no @latest registry reference`);
    }

    const ghTeammate = files.find((f) => f.path === '.github/workflows/ai-teammate.yml')!.content;
    assert.match(ghTeammate, /uses:\s*IstiN\/dmtools-agentic-workflows\/\.github\/workflows\/factory-teammate\.yml@main/);
    assert.ok(ghTeammate.includes(
      '      # Local mode: packs come from the committed setup zip; sidecar verified by the fetch script (upstream #109).\n'
      + `      factory_setup_zip: ${SETUP_ARTIFACT_ZIP_PATH}\n`,
    ), 'factory_setup_zip rides inside the reusable-workflow with: block');
    const parsedGh = parse(ghTeammate);
    assert.equal(parsedGh.jobs.teammate.with.factory_setup_zip, SETUP_ARTIFACT_ZIP_PATH,
      'rendered ai-teammate.yml stays valid YAML with factory_setup_zip inside `with`');

    const glTeammate = renderGitlabMachineSmFiles(cfg).find((f) => f.path === 'ai-teammate.yml')!.content;
    assert.equal(glTeammate.match(/FACTORY_SETUP_ZIP: "\.dmtools\/factory-setup\.zip"/g)?.length, 2,
      'both ai-teammate and ai-teammate-auto carry the pipeline variable');
  });

  it('OFF: no artifact files, templates byte-match the old shape', async () => {
    const offCfg = { ...validConfig(), setupArtifact: false, setupArtifactZip: await artifact() };
    const files = renderFiles(offCfg);
    assert.equal(files.some((f) => f.path === SETUP_ARTIFACT_ZIP_PATH), false);
    assert.equal(files.some((f) => f.path === SETUP_ARTIFACT_SIDECAR_PATH), false);
    assert.equal(files.some((f) => f.path === `${SETUP_PACKS_DIR}/catalog.json`), false);
    assert.equal(files.some((f) => f.path.startsWith(`${SETUP_PACKS_DIR}/`)), false, 'no pack files in download mode');
    assert.equal(isSetupArtifactEnabled(offCfg), false);

    for (const [runnerPath] of RUNNER_PACK_PATHS) {
      const runner = JSON.parse(files.find((f) => f.path === runnerPath)!.content);
      assert.match(runner.parent.path, /@latest$/, `${runnerPath} keeps the registry form in download mode`);
      assert.ok(!runner.parent.path.includes('.dmtools/packs/'));
    }

    const ghTeammate = files.find((f) => f.path === '.github/workflows/ai-teammate.yml')!.content;
    assert.ok(!ghTeammate.includes('factory_setup_zip'));
    assert.ok(!ghTeammate.includes('@@'));
    assert.ok(ghTeammate.includes(
      '    with:\n      runner: ubuntu-latest\n      issue: ${{ github.event.issue.number || github.event.inputs.issue }}',
    ), 'with-block matches the pre-local-mode shape');

    const glTeammate = renderGitlabMachineSmFiles(offCfg).find((f) => f.path === 'ai-teammate.yml')!.content;
    assert.ok(!glTeammate.includes('FACTORY_SETUP_ZIP'));
    assert.ok(!glTeammate.includes('@@'));
    assert.ok(glTeammate.includes('  AGENT_HANDLE: "ai-teammate"\n\nai-teammate-auto:'),
      'variables-block matches the pre-local-mode shape');
  });

  it('defaults without a fetched zip fall back to the legacy download-mode render', async () => {
    const legacy = renderFiles({ ...validConfig(), setupArtifact: false });
    const fallback = renderFiles(validConfig());
    assert.deepEqual(fallback, legacy, 'ON without artifact bytes renders exactly the legacy file set');
  });

  it('fetchSetupArtifact picks the newest agents-rel release, verifies zip + catalog + the four leg packs', async () => {
    const sha = await toHex(ZIP_BYTES);
    const sidecarText = `${sha}  ${ASSET_NAME}\n`;
    const catalogText = JSON.stringify(Object.fromEntries(PACK_AGENTS.map((a) => [a, PACK_VERSIONS[a]])));
    const packAssets = await Promise.all(PACK_AGENTS.map(async (agent) => {
      const bytes = packBytes(agent);
      const name = `${agent}-${PACK_VERSIONS[agent]}.zip`;
      return {
        name,
        bytes,
        sidecarText: `${await toHex(bytes)}  ${name}\n`,
        url: `https://api.example/pack-${agent}`,
        sidecarUrl: `https://api.example/pack-${agent}-sidecar`,
      };
    }));
    const releases = [
      {
        tag_name: 'agents-rel-20261217-162739',
        assets: [
          { name: 'sm-0.1.413.zip', size: 1, url: 'https://api.github.com/repos/IstiN/dmtools-agents/releases/assets/99' },
          { name: 'factory-setup-20261217162736.zip', size: ZIP_BYTES.byteLength, url: 'https://api.example/assets-zip' },
          { name: 'factory-setup-20261217162736.zip.sha256', size: sidecarText.length, url: 'https://api.example/assets-sidecar' },
          { name: 'catalog.json', size: catalogText.length, url: 'https://api.example/assets-catalog' },
          ...packAssets.flatMap((p) => [
            { name: p.name, size: p.bytes.byteLength, url: p.url },
            { name: `${p.name}.sha256`, size: p.sidecarText.length, url: p.sidecarUrl },
          ]),
        ],
      },
      {
        tag_name: 'agents-rel-20261215-100458',
        assets: [{ name: 'factory-setup-old.zip', size: 1, url: 'https://api.example/never' }],
      },
    ];
    const calls: Array<{ url: string; accept?: string }> = [];
    const fakeFetch = (async (url: string | URL, init?: { headers?: Record<string, string> }) => {
      const href = String(url);
      calls.push({ url: href, accept: init?.headers?.Accept });
      if (href.includes('/releases')) return new Response(JSON.stringify(releases), { status: 200 });
      if (href === 'https://api.example/assets-zip') return new Response(ZIP_BYTES, { status: 200 });
      if (href === 'https://api.example/assets-sidecar') return new Response(sidecarText, { status: 200 });
      if (href === 'https://api.example/assets-catalog') return new Response(catalogText, { status: 200 });
      for (const pack of packAssets) {
        if (href === pack.url) return new Response(pack.bytes, { status: 200 });
        if (href === pack.sidecarUrl) return new Response(pack.sidecarText, { status: 200 });
      }
      throw new Error(`unexpected fetch ${href}`);
    }) as typeof fetch;

    const zip = await fetchSetupArtifact(fakeFetch);
    assert.equal(zip.name, ASSET_NAME, 'original asset filename preserved');
    assert.equal(zip.releaseTag, 'agents-rel-20261217-162739', 'newest agents-rel-* release wins');
    assert.equal(zip.size, ZIP_BYTES.byteLength);
    assert.equal(zip.sha256, sha);
    assert.equal(zip.sidecar, sidecarText);
    assert.equal(zip.base64, Buffer.from(ZIP_BYTES).toString('base64'));
    assert.deepEqual(calls.find((c) => c.url === 'https://api.example/assets-zip')?.accept, 'application/octet-stream');
    assert.ok(calls.every((c) => !c.url.includes('/never')), 'only the newest release is touched');

    assert.equal(zip.catalog, catalogText, 'catalog.json carried verbatim');
    assert.deepEqual(zip.packs.map((p) => [p.agent, p.version]),
      PACK_AGENTS.map((a) => [a, PACK_VERSIONS[a]]), 'all four leg packs resolved from the catalog');
    for (const pack of packAssets) {
      const fetched = zip.packs.find((p) => p.agent === pack.name.replace(/-\d+\.\d+\.\d+\.zip$/, ''))!;
      assert.ok(fetched, `${pack.name} downloaded`);
      assert.equal(fetched.base64, Buffer.from(pack.bytes).toString('base64'));
      assert.equal(fetched.sidecar, pack.sidecarText, 'pack sidecar kept verbatim (rename-tolerant contract)');
    }
    const packUrls = packAssets.flatMap((p) => [p.url, p.sidecarUrl]);
    for (const url of packUrls) {
      assert.ok(calls.some((c) => c.url === url), `${url} fetched`);
      assert.equal(calls.find((c) => c.url === url)?.accept, 'application/octet-stream');
    }
  });

  it('fetchSetupArtifact throws a clear error on sidecar mismatch', async () => {
    const sha = await toHex(ZIP_BYTES);
    const wrongSidecar = `${'a'.repeat(64)}  ${ASSET_NAME}\n`;
    const releases = [{
      tag_name: 'agents-rel-20261217-162739',
      assets: [
        { name: ASSET_NAME, size: ZIP_BYTES.byteLength, url: 'https://api.example/assets-zip' },
        { name: `${ASSET_NAME}.sha256`, size: wrongSidecar.length, url: 'https://api.example/assets-sidecar' },
      ],
    }];
    const fakeFetch = (async (url: string | URL) => {
      const href = String(url);
      if (href.includes('/releases')) return new Response(JSON.stringify(releases), { status: 200 });
      if (href === 'https://api.example/assets-zip') return new Response(ZIP_BYTES, { status: 200 });
      if (href === 'https://api.example/assets-sidecar') return new Response(wrongSidecar, { status: 200 });
      throw new Error(`unexpected fetch ${href}`);
    }) as typeof fetch;
    await assert.rejects(fetchSetupArtifact(fakeFetch), (e: Error) => {
      assert.match(e.message, /SHA-256 mismatch/);
      assert.match(e.message, new RegExp(sha.slice(0, 8)));
      return true;
    });
  });
});

describe('Issue #783 — CI & Quality Gate step in FactorySetup UI', () => {
  it('renders Step 4 CI & Quality Gate section with crap4* presets, CI workflow file/name, and required checks inputs', () => {
    const setupTsx = readFileSync(resolve(here, '../src/components/FactorySetup.tsx'), 'utf8');
    assert.match(setupTsx, /href="#step-ci"/);
    assert.match(setupTsx, /<section id="step-ci" className="factory__card">/);
    assert.match(setupTsx, /CI &amp; Quality Gate/);
    assert.match(setupTsx, /\['crap4',\s*'Generate crap4\* quality gate'\]/);
    assert.match(setupTsx, /id="f-quality-preset"/);
    assert.match(setupTsx, /QUALITY_PRESETS\.map/);
    assert.match(setupTsx, /id="f-checks"/);
    assert.match(setupTsx, /Checks \(comma-separated\)/);
    assert.match(setupTsx, /\['ciFile',\s*'CI workflow file'/);
    assert.match(setupTsx, /\['ciName',\s*'CI workflow name'/);
  });
});
