package com.hippo.ehviewer.spider;

import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.EhApplication;
import com.hippo.ehviewer.EhDB;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.data.GalleryInfo;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;

import javax.net.SocketFactory;

import okhttp3.OkHttpClient;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/** Pins that a dead address of the site costs a wait, not the request. */
@RunWith(RobolectricTestRunner.class)
@Config(application = SpiderQueenDeadAddressTest.BareApplication.class)
public class SpiderQueenDeadAddressTest {

    private static final int TIMEOUT_SECONDS = 1;
    private static final int PATIENCE_MS = 10_000;

    public static class BareApplication extends EhApplication {
        @Override
        public void onCreate() {}
    }

    /** Connecting to the dead address takes the whole timeout, as when every packet is lost. */
    private static final class Network extends SocketFactory {
        private final InetAddress dead;

        Network(InetAddress dead) {
            this.dead = dead;
        }

        @Override
        public Socket createSocket() {
            return new Socket() {
                @Override
                public void connect(SocketAddress endpoint, int timeout) throws IOException {
                    if (!dead.equals(((InetSocketAddress) endpoint).getAddress())) {
                        super.connect(endpoint, timeout);
                        return;
                    }
                    try {
                        Thread.sleep(timeout);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new SocketTimeoutException();
                }
            };
        }

        @Override
        public Socket createSocket(String host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress from, int fromPort) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress from, int fromPort) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    public void theNextAddressIsAskedWhenTheFirstNeverAnswers() throws Exception {
        EhApplication app = (EhApplication) RuntimeEnvironment.getApplication();
        Settings.initialize(app);
        SpiderDen.initialize(app);
        EhDB.initialize(app);
        Settings.setDownloadTimeout(TIMEOUT_SECONDS);
        GalleryInfo info = new GalleryInfo();
        info.gid = 2795529L;
        info.token = "0123456789";

        try (ServerSocket site = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            InetAddress dead = InetAddress.getByAddress(new byte[]{(byte) 192, 0, 2, 1});
            OkHttpClient client = new OkHttpClient.Builder()
                    .dns(host -> Arrays.asList(dead, site.getInetAddress()))
                    .socketFactory(new Network(dead))
                    .addInterceptor(chain -> chain.proceed(chain.request().newBuilder().url(
                            chain.request().url().newBuilder().scheme("http").port(site.getLocalPort()).build()).build()))
                    .build();
            ReflectionHelpers.setField(app, "mOkHttpClient", client);
            ReflectionHelpers.setField(app, "mImageOkHttpClient", client);

            SpiderQueen queen = SpiderQueen.obtainSpiderQueen(app, info, SpiderQueen.MODE_READ);
            try {
                assertTrue("the dead address used up the request", isAsked(site));
            } finally {
                SpiderQueen.releaseSpiderQueen(queen, SpiderQueen.MODE_READ);
            }
        }
    }

    private static boolean isAsked(ServerSocket site) throws IOException {
        site.setSoTimeout(PATIENCE_MS);
        try (Socket ignored = site.accept()) {
            return true;
        } catch (SocketTimeoutException e) {
            return false;
        }
    }
}
