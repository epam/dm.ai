// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2024 EPAM Systems, Inc.

package com.github.istin.dmtools.atlassian.confluence;

import com.github.istin.dmtools.atlassian.confluence.model.Attachment;
import com.github.istin.dmtools.atlassian.confluence.model.Content;
import com.github.istin.dmtools.atlassian.confluence.model.ContentResult;
import com.github.istin.dmtools.common.kb.KnowledgeBaseConfig;
import com.github.istin.dmtools.common.utils.PropertyReader;
import com.github.istin.dmtools.report.ReportUtils;
import com.github.istin.dmtools.report.freemarker.GenericReport;
import freemarker.template.TemplateException;
import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.util.List;

public class BasicConfluence extends Confluence {

    private static final Logger logger = LogManager.getLogger(BasicConfluence.class);

    public static KnowledgeBaseConfig CONFIG;
    public static final String AUTH_TYPE;

    static {
        PropertyReader propertyReader = new PropertyReader();
        CONFIG = new KnowledgeBaseConfig();
        CONFIG.setPath(propertyReader.getConfluenceBasePath());
        // Delegate token resolution to the shared PropertyReader logic: it handles Bearer auth
        // (raw CONFLUENCE_API_TOKEN, no base64), Basic (base64 email:token) and the legacy
        // CONFLUENCE_LOGIN_PASS_TOKEN property (epam/dm.ai#912).
        CONFIG.setAuth(propertyReader.getConfluenceLoginPassToken());
        CONFIG.setType(KnowledgeBaseConfig.Type.CONFLUENCE);
        CONFIG.setWorkspace(propertyReader.getConfluenceDefaultSpace());
        CONFIG.setGraphQLPath(propertyReader.getConfluenceGraphQLPath());
        CONFIG.setApiVersion(propertyReader.getConfluenceApiVersion());
        AUTH_TYPE = propertyReader.getConfluenceAuthType();
    }

    private static BasicConfluence instance;

    public static synchronized BasicConfluence getInstance() throws IOException {
        if (instance == null) {
            if (CONFIG.getPath() == null || CONFIG.getPath().isEmpty()) {
                logger.debug("Confluence configuration not found. Set CONFLUENCE_BASE_PATH and CONFLUENCE_EMAIL+CONFLUENCE_API_TOKEN (or CONFLUENCE_LOGIN_PASS_TOKEN).");
                return null;
            }
            if (CONFIG.getAuth() == null || CONFIG.getAuth().trim().isEmpty()) {
                logger.warn("CONFLUENCE_BASE_PATH is set, but authentication token is missing. Set CONFLUENCE_EMAIL+CONFLUENCE_API_TOKEN or CONFLUENCE_LOGIN_PASS_TOKEN.");
                return null;
            }
            instance = new BasicConfluence(CONFIG.getPath(), CONFIG.getAuth(), CONFIG.getWorkspace());
            instance.setGraphQLPath(CONFIG.getGraphQLPath());
            if (CONFIG.getApiVersion() != null) {
                instance.setApiVersion(CONFIG.getApiVersion());
            }
            if (AUTH_TYPE != null) {
                instance.setAuthType(AUTH_TYPE);
            }
        }
        return instance;
    }

    public BasicConfluence(String basePath, String authorization, String defaultSpace) throws IOException {
        super(basePath, authorization, LogManager.getLogger(BasicConfluence.class), defaultSpace);
    }

    public Content updatePage(Content content, String body) throws IOException {
        return updatePage(content.getId(), content.getTitle(), content.getParentId(), body, getDefaultSpace());
    }

    public Content updatePage(String contentId, String title, String parentId, String body) throws IOException {
        return updatePage(contentId, title, parentId, body, getDefaultSpace());
    }

    public Content findContent(String title) throws IOException {
        return findContent(title, getDefaultSpace());
    }

    public List<Attachment> contentAttachments(String contentId) throws IOException {
        return getContentAttachments(contentId);
    }

    public Content publishPageToDefaultSpace(String rootPage, String subPage, GenericReport genericReport) throws IOException, TemplateException {
        String name = genericReport.getName();
        new ReportUtils().write(name, "table_report", genericReport, null);
        String subPageName = subPage == null ? rootPage : subPage;
        Content content = findOrCreate(name, findContent(subPageName).getId(), "");
        File file = new File("reports/" + ReportUtils.getReportFileName(name) + ".html");

        String fileContent = FileUtils.readFileToString(file, "UTF-8");

        updatePage(content.getId(), name, findContent(subPageName).getId(), macroCloudHTML(fileContent));
        return content;
    }

    public void attachFileToPageInDefaultSpace(String contentTitle, File file) throws IOException {
        Content content = findContent(contentTitle);
        attachFileToPage(content.getId(), file);
        insertImageInPageBody(getDefaultSpace(), content.getId(), file.getName());
    }

    public List<Content> getChildrenOfContentByName(String contentName) throws IOException {
        return getChildrenOfContentByName(getDefaultSpace(), contentName);
    }
}
