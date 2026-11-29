package com.nebula.start;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nebula.auth.controller.AuthController;
import com.nebula.auth.filter.JwtAuthenticationFilter;
import com.nebula.auth.provider.*;
import com.nebula.auth.security.*;
import com.nebula.auth.service.*;
import com.nebula.auth.util.JwtUtil;
import com.nebula.article.controller.ArticleController;
import com.nebula.article.controller.ArticleQuestionController;
import com.nebula.article.controller.WritingAssistantController;
import com.nebula.article.entity.Article;
import com.nebula.article.service.ArticleReadAccess;
import com.nebula.article.service.ArticleService;
import com.nebula.article.service.impl.ArticleQuestionServiceImpl;
import com.nebula.article.service.impl.MockArticleQuestionModel;
import com.nebula.article.service.impl.MockWritingModel;
import com.nebula.article.service.impl.WritingAssistantProperties;
import com.nebula.article.service.impl.WritingAssistantServiceImpl;
import com.nebula.api.controller.ApiController;
import com.nebula.api.controller.GlobalSearchController;
import com.nebula.api.service.GlobalSearchService;
import com.nebula.api.facade.*;
import com.nebula.common.config.CorsConfig;
import com.nebula.common.exception.*;
import com.nebula.common.security.*;
import com.nebula.common.util.ClientIpResolver;
import com.nebula.role.service.*;
import com.nebula.start.config.SecurityConfig;
import com.nebula.user.entity.User;
import com.nebula.user.mapper.UserMapper;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 实际Security与MVC链配合真实JWT，替身隔离数据库、Redis和业务写入，不启动服务器。 */
class RequestProtectionSecurityTest {
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;
    private UserMapper users;
    private ResourceGuard resources;
    private AuthService auth;
    private JwtUtil jwt;
    private TokenSessionService sessions;
    private RequestProtectionProperties limits;
    private User user;
    private String token;

    @BeforeEach void setup() {
        context = new AnnotationConfigWebApplicationContext(); context.setServletContext(new MockServletContext());
        context.register(Config.class); context.refresh();
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(context.getBean("springSecurityFilterChain",Filter.class)).build();
        users=context.getBean(UserMapper.class); resources=context.getBean(ResourceGuard.class); auth=context.getBean(AuthService.class);
        jwt=context.getBean(JwtUtil.class); sessions=context.getBean(TokenSessionService.class); limits=context.getBean(RequestProtectionProperties.class);
        user=User.create().setId(42L).setNid("42").setUsername("防护回归").setPassword("test-only-hash").setStatus(0).setDeleted(0);
        when(users.selectOneByCondition(any())).thenReturn(user);
        when(sessions.isActive(anyString(),any())).thenReturn(true);
        when(context.getBean(RoleService.class).getRolesByUserId(42L)).thenReturn(List.of());
        when(context.getBean(PermissionService.class).getPermissionsByUserId(42L)).thenReturn(List.of("article:list","article:create"));
        when(resources.enter(any(),anyString(),any())).thenAnswer(call -> (ResourceGuard.Permit) () -> {});
        token=jwt.createToken(user);
    }

    @AfterEach void cleanup() { context.close(); org.springframework.security.core.context.SecurityContextHolder.clearContext(); }

    @Test void admissionRejectsBeforeAnyAuthenticationDependencyDespiteRouteAndForwardedHeaderChanges() throws Exception {
        limits.setIpRequests(1);
        mvc.perform(get("/not-a-route").header("Authorization","Bearer "+token)).andExpect(status().isNotFound());
        clearInvocations(users,sessions,context.getBean(RoleService.class),context.getBean(PermissionService.class));
        mvc.perform(get("/articles").header("Authorization","Bearer "+token).header("X-Forwarded-For","192.0.2.200"))
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After")).andExpect(header().string("Cache-Control","no-store"));
        verifyNoInteractions(users,sessions,context.getBean(RoleService.class),context.getBean(PermissionService.class));
    }

    @Test void ordinaryReadsShareOneBusinessBudgetAndHeadIsCovered() throws Exception {
        var count = new AtomicInteger();
        when(resources.enter(eq(ResourceGuard.Work.READ),anyString(),eq(42L))).thenAnswer(call -> {
            if (count.incrementAndGet()>2) throw new ResourceLimitException(429,3,"读取繁忙");
            return (ResourceGuard.Permit) () -> {};
        });
        mvc.perform(get("/articles").header("Authorization","Bearer "+token)).andExpect(status().isOk());
        mvc.perform(get("/api/profile/42").header("Authorization","Bearer "+token)).andExpect(status().isOk());
        mvc.perform(head("/articles/1").header("Authorization","Bearer "+token)).andExpect(status().isTooManyRequests());
        assertEquals(3,count.get());
    }

    @Test void publicReadsUseAnonymousBudgetAndReleaseItForLaterRequests() throws Exception {
        var permits = new AtomicInteger();
        var released = new AtomicInteger();
        when(resources.enter(eq(ResourceGuard.Work.READ), anyString(), isNull())).thenAnswer(call -> {
            if (permits.incrementAndGet() == 2) throw new ResourceLimitException(429, 3, "读取繁忙");
            return (ResourceGuard.Permit) () -> released.incrementAndGet();
        });
        mvc.perform(get("/articles/published")).andExpect(status().isOk());
        mvc.perform(head("/articles/1")).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "3"));
        mvc.perform(head("/articles/1")).andExpect(status().isOk());
        assertEquals(3, permits.get());
        assertEquals(2, released.get());
        verifyNoInteractions(users);
    }

    @Test void invalidTokensReadOnlyPublicRoutesAndGuestWritesStayProtected() throws Exception {
        mvc.perform(get("/articles/published").header("Authorization", "Bearer invalid-token"))
                .andExpect(status().isOk());
        for (var request : List.of(get("/articles"), get("/articles/1/edit"), get("/articles/1/export"),
                get("/comments"), get("/reading/1"), get("/search/index/status"), get("/series/1/edit"), post("/articles/drafts"),
                put("/articles/edit"), delete("/articles/1"), put("/articles/like"), put("/comments/release"))) {
            mvc.perform(request.header("Authorization", "Bearer invalid-token")).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(users);
        var service = context.getBean(ArticleService.class);
        verify(service).pagePublishedArticles(any());
        verifyNoMoreInteractions(service);
    }

    @Test void guestSearchHeadAndGetUseTheSearchBudget() throws Exception {
        var search = context.getBean(GlobalSearchService.class);
        mvc.perform(get("/search").param("q", "公开")).andExpect(status().isOk());
        when(resources.enter(eq(ResourceGuard.Work.SEARCH), anyString(), isNull()))
                .thenThrow(new ResourceLimitException(429, 4, "搜索繁忙"));
        mvc.perform(head("/search").param("q", "公开")).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "4"));
        verify(resources, times(2)).enter(eq(ResourceGuard.Work.SEARCH), anyString(), isNull());
        verify(search).search("公开", "all", 1, 12);
        verifyNoMoreInteractions(search);
    }

    @Test void giantJsonIsRejectedBeforeJwtOrLoginService() throws Exception {
        mvc.perform(post("/auth/login").contentType("application/json").content(" ".repeat(limits.getLoginBytes()+1))
                        .header("Authorization","Bearer "+token).with(request -> {request.removeHeader("Content-Length"); return request;}))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.code").value(413));
        verifyNoInteractions(users,auth,context.getBean(AuthAbuseProtection.class));
    }

    @Test void loginUpperBoundsRejectHugeFieldsButHistoricalShortPasswordsReachAuthentication() throws Exception {
        mvc.perform(post("/auth/login").contentType("application/json").content("{\"account\":\""+"a".repeat(129)+"\",\"password\":\"x\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/auth/login").contentType("application/json").content("{\"account\":\"42\",\"password\":\""+"x".repeat(1025)+"\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(auth);
        mvc.perform(post("/auth/login").contentType("application/json").content("{\"account\":\"42\",\"password\":\"1\"}"))
                .andExpect(status().isOk());
        verify(auth).login(argThat(dto -> dto.getAccount().equals("42") && dto.getPassword().equals("1")), any());
    }

    @Test void maximumEditorContentAndUnicodeSurviveTheFullChain() throws Exception {
        String content="星".repeat(199998)+"🌌";
        String body=new ObjectMapper().writeValueAsString(Map.of("title","长正文回归","content",content,"categoryId",1,"tagIds",List.of()));
        mvc.perform(post("/articles/create").contentType("application/json;charset=UTF-8").content(body).header("Authorization","Bearer "+token))
                .andExpect(status().isOk());
        verify(context.getBean(ArticleService.class)).createArticle(argThat(dto -> dto.getContent().equals(content)));
    }

    @Test void simultaneousNormalPageRequestsFitDefaultLimitsAndAFullSlotIsReleased() throws Exception {
        int parallel=8;
        limits.setIpConcurrency(parallel);
        var redis=mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),anyList(),any(Object[].class))).thenReturn(0L);
        var actualResources=new ResourceGuard(redis,new ResourceLimitProperties());
        when(resources.enter(any(),anyString(),any())).thenAnswer(call -> actualResources.enter(call.getArgument(0),call.getArgument(1),call.getArgument(2)));
        var entered=new CountDownLatch(parallel); var release=new CountDownLatch(1);
        when(context.getBean(ArticleService.class).pageArticles(any(),any(),anyBoolean())).thenAnswer(call -> {
            entered.countDown(); assertTrue(release.await(10,TimeUnit.SECONDS)); return null;
        });
        var pool=Executors.newFixedThreadPool(parallel);
        var futures=new ArrayList<Future<Integer>>();
        try {
            for(int i=0;i<parallel;i++) futures.add(pool.submit(() -> mvc.perform(get("/articles").header("Authorization","Bearer "+token)).andReturn().getResponse().getStatus()));
            assertTrue(entered.await(10,TimeUnit.SECONDS),"正常页面的并行读取应能通过两层预算");
            mvc.perform(get("/articles").header("Authorization","Bearer "+token)).andExpect(status().isTooManyRequests());
            verify(users,times(parallel)).selectOneByCondition(any());
            release.countDown();
            for(var result:futures) assertEquals(200,result.get(10,TimeUnit.SECONDS));
        } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS)); }
        mvc.perform(get("/articles").header("Authorization","Bearer "+token)).andExpect(status().isOk());
    }

    @Test void revokedSessionsAndMissingTokensRemainUnauthorizedAndCorsPreflightStillWorks() throws Exception {
        mvc.perform(get("/articles")).andExpect(status().isUnauthorized());
        when(sessions.isActive(anyString(),any())).thenReturn(false);
        mvc.perform(get("/articles").header("Authorization","Bearer "+token)).andExpect(status().isUnauthorized());
        mvc.perform(options("/articles").header("Origin","http://localhost:5173").header("Access-Control-Request-Method","GET"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin","http://localhost:5173"));
    }

    @Test void writingAssistantRequiresArticlePermissionsAndUsesDedicatedBudget() throws Exception {
        String path = "/article-writing-assistant";
        String body = """
                {"task":"TITLE","text":"写作助手验收。"}
                """;
        String existing = """
                {"articleId":72,"task":"TITLE","text":"写作助手验收。"}
                """;
        mvc.perform(post(path).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.provider").value("mock")).andExpect(jsonPath("$.data.text").value("写作助手验收｜实践笔记"));
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json").content(existing))
                .andExpect(status().isForbidden());
        var articles = context.getBean(ArticleService.class);
        verifyNoInteractions(articles);
        when(context.getBean(PermissionService.class).getPermissionsByUserId(42L)).thenReturn(List.of("article:update"));
        when(articles.getArticleForEdit(72L)).thenThrow(new BusinessException(com.nebula.common.exception.code.ArticleErrorCode.ARTICLE_ACCESS_DENIED));
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json").content(existing))
                .andExpect(status().isForbidden());
        verify(articles).getArticleForEdit(72L);
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        when(resources.enter(eq(ResourceGuard.Work.WRITING_ASSISTANT), anyString(), eq(42L)))
                .thenThrow(new ResourceLimitException(429, 6, "调用过于频繁"));
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json").content(existing))
                .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "6"));
    }

    @Test void writingAssistantRejectsMissingSelectionAndOversizedMaterial() throws Exception {
        String path = "/article-writing-assistant";
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json")
                        .content("{\"task\":\"POLISH\",\"title\":\"草稿\",\"text\":\"  \"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请先选中要修改的正文"));
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json")
                        .content("{\"task\":\"SUMMARY\",\"text\":\"" + "字".repeat(6001) + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test void databaseFailureDuringAuthenticationIsRetryableAndDoesNotLeaveAnIdentity() throws Exception {
        when(users.selectOneByCondition(any())).thenThrow(new org.springframework.jdbc.CannotGetJdbcConnectionException("内部连接地址"));
        mvc.perform(get("/articles").header("Authorization", "Bearer " + token))
                .andExpect(status().isServiceUnavailable()).andExpect(header().exists("Retry-After"))
                .andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(context.getBean(ArticleService.class));
        doReturn(user).when(users).selectOneByCondition(any());
        when(context.getBean(PermissionService.class).getPermissionsByUserId(42L))
                .thenThrow(new org.mybatis.spring.MyBatisSystemException("权限读取失败", new org.springframework.dao.QueryTimeoutException("权限查询超时")));
        mvc.perform(get("/articles").header("Authorization", "Bearer " + token))
                .andExpect(status().isServiceUnavailable()).andExpect(header().exists("Retry-After"));
        verifyNoInteractions(context.getBean(ArticleService.class));
        mvc.perform(get("/articles")).andExpect(status().isUnauthorized());
    }

    @Test void articleQuestionsStreamOnlyGroundedContentAndReleaseThePermit() throws Exception {
        String path = "/articles/72/questions";
        String body = """
                {"question":"再讲讲","previousQuestions":["Redis 如何用？","还能展开吗？"]}
                """;
        String article = """
                ## 缓存
                Redis 可以减少重复读取。
                ## 数据库
                MySQL 保存正文。
                """;
        when(context.getBean(ArticleReadAccess.class).requirePublishedArticle(72L)).thenReturn(Article.create().setContent(article));
        var released = new CountDownLatch(1);
        when(resources.enter(eq(ResourceGuard.Work.ARTICLE_QUESTION), anyString(), eq(42L)))
                .thenReturn(released::countDown);
        var stream = mvc.perform(post(path).header("Authorization", "Bearer " + token)
                        .contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(request().asyncStarted())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentTypeCompatibleWith("text/event-stream")).andReturn();
        var response = mvc.perform(asyncDispatch(stream)).andExpect(status().isOk()).andReturn().getResponse();
        String events = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(events.contains("event:delta"));
        assertTrue(events.contains("event:sources"));
        assertTrue(events.contains("Redis 可以减少重复读取。"));
        assertFalse(events.contains("MySQL"));
        assertTrue(events.contains("event:done"));
        assertTrue(released.await(2, TimeUnit.SECONDS));
        verify(resources).enter(eq(ResourceGuard.Work.ARTICLE_QUESTION), anyString(), eq(42L));
        verify(resources, never()).enter(eq(ResourceGuard.Work.WRITE), anyString(), any());
    }

    @Test void privateArticlesAndUnauthorizedReadersNeverStartQuestionStreams() throws Exception {
        String path = "/articles/72/questions";
        String body = "{\"question\":\"总结正文\"}";
        var readAccess = context.getBean(ArticleReadAccess.class);
        mvc.perform(post(path).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        when(context.getBean(PermissionService.class).getPermissionsByUserId(42L)).thenReturn(List.of("article:create"));
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json").content(body))
                .andExpect(status().isForbidden()).andExpect(request().asyncNotStarted());
        verifyNoInteractions(readAccess);
        when(context.getBean(PermissionService.class).getPermissionsByUserId(42L)).thenReturn(List.of("article:list"));
        when(readAccess.requirePublishedArticle(72L)).thenThrow(new BusinessException(com.nebula.common.exception.code.ArticleErrorCode.ARTICLE_NOT_FOUND));
        mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType("application/json").content(body))
                .andExpect(status().isNotFound()).andExpect(request().asyncNotStarted());
        verify(readAccess).requirePublishedArticle(72L);
    }

    @Configuration(proxyBeanMethods=false)
    @EnableWebMvc @EnableWebSecurity
    @Import({SecurityConfig.class, CorsConfig.class, AuthController.class, ArticleController.class, ApiController.class, GlobalSearchController.class,
            GlobalExceptionHandler.class, WritingAssistantController.class, WritingAssistantServiceImpl.class,
            MockWritingModel.class, WritingAssistantProperties.class, ArticleQuestionController.class,
            ArticleQuestionServiceImpl.class, MockArticleQuestionModel.class, ResourceLimitProperties.class})
    static class Config {
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean com.nebula.common.util.SecurityUtils securityUtils() { return new com.nebula.common.util.SecurityUtils(); }
        @Bean RequestProtectionProperties limits() { return new RequestProtectionProperties(); }
        @Bean RequestAdmissionGuard admission(RequestProtectionProperties limits) { return new RequestAdmissionGuard(limits); }
        @Bean ClientIpResolver ips() { return new ClientIpResolver(List.of()); }
        @Bean ResourceGuard resources() { return mock(ResourceGuard.class); }
        @Bean UserMapper users() { return mock(UserMapper.class); }
        @Bean RoleService roles() { return mock(RoleService.class); }
        @Bean PermissionService permissions() { return mock(PermissionService.class); }
        @Bean TokenSessionService sessions() { return mock(TokenSessionService.class); }
        @Bean JwtUtil jwt(TokenSessionService sessions) { return new JwtUtil(sessions, Base64.getEncoder().encodeToString(io.jsonwebtoken.Jwts.SIG.HS256.key().build().getEncoded()),7200000); }
        @Bean JwtAuthenticationFilter jwtFilter(JwtUtil jwt,UserMapper users,RoleService roles,PermissionService permissions) { return new JwtAuthenticationFilter(jwt,users,roles,permissions); }
        @Bean JwtAccessDeniedHandler denied() { return new JwtAccessDeniedHandler(); }
        @Bean JwtAuthenticationEntryPoint unauthorized() { return new JwtAuthenticationEntryPoint(); }
        @Bean UserDetailsService userDetails() { return mock(UserDetailsService.class); }
        @Bean EmailAuthenticationProvider email() { return mock(EmailAuthenticationProvider.class); }
        @Bean PhoneAuthenticationProvider phone() { return mock(PhoneAuthenticationProvider.class); }
        @Bean AuthService auth() { return mock(AuthService.class); }
        @Bean AuthAbuseProtection abuse() { return mock(AuthAbuseProtection.class); }
        @Bean ArticleService articles() { return mock(ArticleService.class); }
        @Bean ArticleReadAccess articleReadAccess() { return mock(ArticleReadAccess.class); }
        @Bean GlobalSearchService search() { return mock(GlobalSearchService.class); }
        @Bean UserProfileFacade profiles() { return mock(UserProfileFacade.class); }
        @Bean TagHomeFacade tags() { return mock(TagHomeFacade.class); }
    }
}
