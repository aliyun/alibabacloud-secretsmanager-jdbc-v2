package com.aliyun.kms.secretsmanager.v2;

import com.aliyun.kms.secretsmanager.v2.utils.Constants;
import com.aliyuncs.kms.secretsmanager.client.v2.SecretCacheClient;
import com.aliyuncs.kms.secretsmanager.client.v2.model.SecretInfo;
import com.aliyuncs.kms.secretsmanager.client.v2.utils.CacheClientConstant;
import com.aliyuncs.kms.secretsmanager.client.v2.utils.CommonLogger;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * connectWithSecret 对调用方 Properties 的保留语义单测：账号/口令由凭据解析值覆盖，
 * 其余连接属性（socketTimeout/connectTimeout 等）必须原样透传底层驱动；且采用复制而非
 * 原地改写，调用方 Properties 对象不得被真实账号口令污染（连接池跨连接复用该对象）。
 * 覆盖首次连接与认证失败重试两条路径，全程离线（桩凭据客户端 + 替身底层驱动）。
 */
public class SecretsManagerDriverPropertiesTest {

    private static final String SECRET_NAME = "test-secret-name";
    private static final String URL = "secrets-manager:mysql://host:3306/db";
    private static final String UNWRAPPED_URL = "jdbc:mysql://host:3306/db";

    private StubCacheClient stubClient;
    private SecretsManagerDriver driver;

    @Before
    public void setUp() {
        // 重试路径经 CommonLogger 记刷新日志；生产面由 client 构建期注册，桩客户端须自行补注册
        if (!CommonLogger.isRegistered(CacheClientConstant.MODE_NAME)) {
            CommonLogger.registerLogger(CacheClientConstant.MODE_NAME,
                    LoggerFactory.getLogger(CacheClientConstant.MODE_NAME));
        }
        CapturingDriver.reset();
        stubClient = new StubCacheClient();
        stubClient.current = secretInfo("acct_v1", "pwd_v1");
        driver = new SecretsManagerDriver(stubClient) {
            @Override
            protected String getRealDriverClass() {
                return CapturingDriver.class.getName();
            }

            @Override
            protected String contactUrl(String host, String port, String dbName) {
                return "jdbc:capture://" + host + ":" + port + "/" + dbName;
            }

            @Override
            protected boolean isAuthError(Exception e) {
                return e instanceof SQLException && ((SQLException) e).getErrorCode() == 1045;
            }
        };
    }

    @Test
    public void testFirstConnectPreservesCallerProperties() throws SQLException {
        Properties caller = callerProps();

        Connection connection = driver.connect(URL, caller);

        assertNotNull(connection);
        assertEquals(UNWRAPPED_URL, CapturingDriver.urls.get(0));
        Properties received = CapturingDriver.infos.get(0);
        assertNotSame(caller, received);
        // 账号口令 = 凭据解析值（覆盖调用方 user=凭据名）
        assertEquals("acct_v1", received.getProperty(Constants.DRIVER_PROPERTIES_KEY_USER));
        assertEquals("pwd_v1", received.getProperty(Constants.DRIVER_PROPERTIES_KEY_PASSWORD));
        // 其余调用方属性原样透传
        assertEquals("5000", received.getProperty("socketTimeout"));
        assertEquals("3000", received.getProperty("connectTimeout"));
        assertEquals("false", received.getProperty("useSSL"));
        // 调用方 Properties 未被污染：user 仍为凭据名、口令未回写
        assertEquals(SECRET_NAME, caller.getProperty(Constants.PROPERTY_NAME_KEY_USER));
        assertNull(caller.getProperty(Constants.DRIVER_PROPERTIES_KEY_PASSWORD));
    }

    @Test
    public void testDefaultsChainPreserved() throws SQLException {
        Properties base = new Properties();
        base.setProperty("socketTimeout", "5000");
        base.setProperty("useSSL", "false");
        Properties caller = new Properties(base);
        caller.setProperty(Constants.PROPERTY_NAME_KEY_USER, SECRET_NAME);
        caller.setProperty("connectTimeout", "3000");

        Connection connection = driver.connect(URL, caller);

        assertNotNull(connection);
        Properties received = CapturingDriver.infos.get(0);
        assertNotSame(caller, received);
        assertEquals("acct_v1", received.getProperty(Constants.DRIVER_PROPERTIES_KEY_USER));
        assertEquals("pwd_v1", received.getProperty(Constants.DRIVER_PROPERTIES_KEY_PASSWORD));
        // 直接条目与 defaults 链上的属性均须透传
        assertEquals("3000", received.getProperty("connectTimeout"));
        assertEquals("5000", received.getProperty("socketTimeout"));
        assertEquals("false", received.getProperty("useSSL"));
        // 调用方对象未被污染
        assertEquals(SECRET_NAME, caller.getProperty(Constants.PROPERTY_NAME_KEY_USER));
        assertNull(caller.getProperty(Constants.DRIVER_PROPERTIES_KEY_PASSWORD));
    }

    @Test
    public void testAuthRetryPreservesCallerProperties() throws SQLException {
        stubClient.afterRefresh = secretInfo("acct_v2", "pwd_v2");
        CapturingDriver.failuresRemaining = 1;
        Properties caller = callerProps();

        Connection connection = driver.connect(URL, caller);

        assertNotNull(connection);
        assertTrue("认证失败应触发 refreshNow", stubClient.refreshCalled);
        assertEquals(2, CapturingDriver.infos.size());
        Properties first = CapturingDriver.infos.get(0);
        assertEquals("acct_v1", first.getProperty(Constants.DRIVER_PROPERTIES_KEY_USER));
        Properties second = CapturingDriver.infos.get(1);
        // 重试跳同样保留调用方属性，账号口令为刷新后的新凭据
        assertEquals("acct_v2", second.getProperty(Constants.DRIVER_PROPERTIES_KEY_USER));
        assertEquals("pwd_v2", second.getProperty(Constants.DRIVER_PROPERTIES_KEY_PASSWORD));
        assertEquals("5000", second.getProperty("socketTimeout"));
        assertEquals("3000", second.getProperty("connectTimeout"));
        assertEquals("false", second.getProperty("useSSL"));
        assertEquals(SECRET_NAME, caller.getProperty(Constants.PROPERTY_NAME_KEY_USER));
        assertNull(caller.getProperty(Constants.DRIVER_PROPERTIES_KEY_PASSWORD));
    }

    private static Properties callerProps() {
        Properties caller = new Properties();
        caller.setProperty(Constants.PROPERTY_NAME_KEY_USER, SECRET_NAME);
        caller.setProperty("socketTimeout", "5000");
        caller.setProperty("connectTimeout", "3000");
        caller.setProperty("useSSL", "false");
        return caller;
    }

    private static SecretInfo secretInfo(String account, String password) {
        SecretInfo info = new SecretInfo();
        info.setSecretValue(String.format("{\"%s\":\"%s\",\"%s\":\"%s\"}",
                Constants.SECRET_INFO_KEY_ACCOUNT_NAME, account,
                Constants.SECRET_INFO_KEY_ACCOUNT_PASSWORD, password));
        return info;
    }

    /** 桩凭据客户端：getSecretInfo 返回预设凭据，refreshNow 切换到刷新后凭据。 */
    private static class StubCacheClient extends SecretCacheClient {

        volatile SecretInfo current;
        volatile SecretInfo afterRefresh;
        volatile boolean refreshCalled;

        @Override
        public SecretInfo getSecretInfo(String secretName) {
            return current;
        }

        @Override
        public boolean refreshNow(String secretName) {
            refreshCalled = true;
            if (afterRefresh != null) {
                current = afterRefresh;
            }
            return true;
        }
    }

    /** 替身底层驱动：记录每次 connect 的 URL 与 Properties 副本，可配置前 N 次以 1045 失败。 */
    public static class CapturingDriver implements Driver {

        static final List<String> urls = new ArrayList<>();
        static final List<Properties> infos = new ArrayList<>();
        static int failuresRemaining;

        static {
            try {
                DriverManager.registerDriver(new CapturingDriver());
            } catch (SQLException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        static void reset() {
            urls.clear();
            infos.clear();
            failuresRemaining = 0;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            urls.add(url);
            Properties copy = (Properties) info.clone();
            infos.add(copy);
            if (failuresRemaining > 0) {
                failuresRemaining--;
                throw new SQLException("access denied", "28000", 1045);
            }
            return (Connection) Proxy.newProxyInstance(CapturingDriver.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> null);
        }

        @Override
        public boolean acceptsURL(String url) {
            return true;
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
