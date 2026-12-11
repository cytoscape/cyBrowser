package edu.ucsf.rbvi.cyBrowser.internal.model;

import java.io.File;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.SwingUtilities;

import org.apache.log4j.Logger;
import org.cef.CefApp;
import org.cef.CefClient;
import org.cef.CefSettings;
import org.cytoscape.application.CyUserLog;

import me.friwi.jcefmaven.CefAppBuilder;
import me.friwi.jcefmaven.CefBuildInfo;
import me.friwi.jcefmaven.EnumProgress;
import me.friwi.jcefmaven.MavenCefAppHandlerAdapter;

/**
 * Owns the (single, per-JVM) Chromium instance.
 *
 * Chromium can be initialized only once per process and its native libraries
 * can be bound to only one class loader, so after the bundle has been stopped
 * (app updated or reinstalled) the browser is unavailable until Cytoscape is
 * restarted.
 *
 * The platform natives (~150 MB) aren't in the app jar: the first time a
 * browser is opened, jcefmaven downloads the ones for this platform (from
 * GitHub or Maven Central) and extracts them into app-data/cyBrowser, once per
 * JCEF version.  That, and starting Chromium, happen on a background thread
 * ({@link #start()}): browsers show their progress until it's ready.
 */
public class CefManager {
	private static final Logger logger = Logger.getLogger(CyUserLog.NAME);
	private static final String INSTALL_PREFIX = "jcef-";

	// Cytoscape gives each app version its own data folder (app-data/cyBrowser-1.4.0),
	// but the natives (150 MB) and the browser profile shouldn't be redone or lost
	// on every upgrade, so they live in app-data/cyBrowser instead
	private static final String DIR_NAME = "cyBrowser";
	private static final String[] OUR_FILES = { "cef-cache", "chromium.log" };

	private final File appDir;
	private final File versionedDir;
	private final String version;
	private final Object lock = new Object();

	private CefAppBuilder builder = null;
	private volatile CefApp app = null;
	private Throwable failure = null;  // Chromium failed to start: final for this JVM
	private volatile boolean shutdown = false;

	// The background setup, while it's running (or has succeeded)
	private final Object startLock = new Object();
	private CompletableFuture<CefApp> starting = null;

	/** Told what the background setup is doing; percent is -1 when unknown */
	public interface ProgressListener {
		void progress(String status, float percent);
	}
	private final List<ProgressListener> listeners = new CopyOnWriteArrayList<>();
	private volatile String lastStatus = "Starting the browser engine";
	private volatile float lastPercent = -1;

	/**
	 * @param versionedDir the app's data folder from CyApplicationConfiguration
	 */
	public CefManager(File versionedDir, String version) {
		this.versionedDir = versionedDir;
		this.appDir = new File(versionedDir.getParentFile(), DIR_NAME);
		this.appDir.mkdirs();
		this.version = version;
	}

	/** True once Chromium is up and browsers can be created */
	public boolean isReady() {
		return app != null;
	}

	/**
	 * Download (first use only) and start Chromium on a background thread.
	 * Returns at once; the future completes, off the EDT, when Chromium is ready.
	 * Calls while setup is running share it; after a failed download a new call
	 * tries again.
	 */
	public CompletableFuture<CefApp> start() {
		synchronized (startLock) {
			if (app != null)
				return CompletableFuture.completedFuture(app);
			if (starting != null)
				return starting;
			CompletableFuture<CefApp> future = new CompletableFuture<>();
			starting = future;
			Thread t = new Thread(() -> {
				try {
					future.complete(getApp());
				} catch (Throwable e) {
					synchronized (startLock) {
						starting = null;  // allow a retry
					}
					future.completeExceptionally(e);
				}
			}, "CyBrowser-chromium-setup");
			t.setDaemon(true);
			t.start();
			return future;
		}
	}

	public void addProgressListener(ProgressListener l) {
		listeners.add(l);
		l.progress(lastStatus, lastPercent);
	}

	public void removeProgressListener(ProgressListener l) {
		listeners.remove(l);
	}

	private void progress(String status, float percent) {
		lastStatus = status;
		lastPercent = percent;
		for (ProgressListener l: listeners)
			l.progress(status, percent);
	}

	/**
	 * Return the Chromium app, downloading and starting it if needed.  That can
	 * take minutes, so outside the background setup only call it once
	 * {@link #isReady()}.
	 */
	public CefApp getApp() {
		if (app != null)
			return app;
		synchronized (lock) {
			if (shutdown)
				throw new IllegalStateException("CyBrowser has been stopped; restart Cytoscape to use it again");
			if (app != null)
				return app;
			if (failure != null)
				throw new IllegalStateException("Chromium failed to start: "+failure.getMessage(), failure);

			// Download/extract first, on its own: a failure here (no network, say)
			// can be retried, and jcefmaven's build() would hang if its own install
			// step had failed before
			try {
				getBuilder().install();
			} catch (Throwable e) {
				logger.error("CyBrowser: unable to download Chromium: "+e.getMessage(), e);
				throw new IllegalStateException("Unable to download the Chromium browser engine ("+e.getMessage()+
				                                ").  Check your internet connection and try again.", e);
			}

			try {
				progress("Starting the browser engine", -1);
				openAWTInternals();
				CefApp a = getBuilder().build();
				if (shutdown) {  // the app stopped while we were starting
					a.dispose();
					throw new IllegalStateException("CyBrowser has been stopped");
				}
				app = a;
				return app;
			} catch (Throwable e) {
				failure = e;
				String msg = e.getMessage();
				if (e instanceof UnsatisfiedLinkError || (e.getCause() instanceof UnsatisfiedLinkError))
					msg = "Chromium is already loaded by a previous copy of CyBrowser; restart Cytoscape. ("+msg+")";
				logger.error("CyBrowser: unable to start Chromium: "+msg, e);
				throw new IllegalStateException("Chromium failed to start: "+msg, e);
			}
		}
	}

	/**
	 * On macOS JCEF finds the native window through AWT internals (sun.awt.AWTAccessor,
	 * sun.lwawt.*), which java.desktop doesn't export, so it fails with an
	 * IllegalAccessError unless the JVM was started with --add-opens for them.
	 * Cytoscape's launchers open java.lang to unnamed modules (which our bundle's
	 * classes are in), so open the packages ourselves.
	 */
	private static void openAWTInternals() {
		if (!System.getProperty("os.name", "").toLowerCase().startsWith("mac"))
			return;
		Module desktop = java.awt.Component.class.getModule();
		try {
			java.lang.reflect.Method open = Module.class.getDeclaredMethod("implAddOpensToAllUnnamed", String.class);
			open.setAccessible(true);
			for (String pkg: new String[] { "sun.awt", "sun.lwawt", "sun.lwawt.macosx" })
				open.invoke(desktop, pkg);
		} catch (Throwable e) {
			logger.warn("CyBrowser: unable to open java.desktop internals for JCEF ("+e+"). If the browser fails, "+
			            "start Cytoscape with --add-opens java.desktop/sun.awt=ALL-UNNAMED "+
			            "--add-opens java.desktop/sun.lwawt=ALL-UNNAMED --add-opens java.desktop/sun.lwawt.macosx=ALL-UNNAMED");
		}
	}

	public CefClient createClient() {
		return getApp().createClient();
	}

	public boolean isShutdown() {
		return shutdown;
	}

	/**
	 * Called (on the EDT) when the bundle stops: shut Chromium down while our
	 * classes can still be loaded.  jcefmaven also disposes it from a JVM shutdown
	 * hook, which would otherwise run after the bundle is gone and fail; once
	 * we've disposed it, that hook finds nothing to do.  Chromium can't be started
	 * again in this JVM, so a reinstalled CyBrowser needs a Cytoscape restart.
	 *
	 * Doesn't take the lock: the background setup may hold it for minutes.
	 */
	public void shutdown() {
		shutdown = true;
		listeners.clear();
		CefApp a = app;
		if (a != null)
			a.dispose();
	}

	/** Wait (not on the EDT, which runs the shutdown) for Chromium to finish shutting down */
	public void awaitTermination(long millis) {
		if (app == null || SwingUtilities.isEventDispatchThread()) return;
		long end = System.currentTimeMillis() + millis;
		try {
			while (CefApp.getState() != CefApp.CefAppState.TERMINATED && System.currentTimeMillis() < end)
				Thread.sleep(50);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		if (CefApp.getState() != CefApp.CefAppState.TERMINATED)
			logger.warn("CyBrowser: Chromium did not shut down within "+millis+"ms");
	}

	// Must be called holding lock
	private CefAppBuilder getBuilder() throws Exception {
		if (builder != null)
			return builder;

		String releaseTag = CefBuildInfo.fromClasspath().getReleaseTag();
		File installDir = new File(appDir, INSTALL_PREFIX+releaseTag);
		removeOldInstalls(installDir);
		removeVersionedLeftovers();

		CefAppBuilder b = new CefAppBuilder();
		b.setInstallDir(installDir);
		b.setProgressHandler((state, percent) -> {
			switch (state) {
				case DOWNLOADING:
					progress("Downloading the Chromium browser engine (first use only, about 150 MB)", percent);
					break;
				case EXTRACTING:
					logger.info("CyBrowser: extracting Chromium into "+installDir);
					progress("Installing the Chromium browser engine", -1);
					break;
				case INITIALIZED:
					logger.info("CyBrowser: Chromium "+releaseTag+" started");
					break;
				default:
					break;
			}
		});

		CefSettings settings = b.getCefSettings();
		settings.windowless_rendering_enabled = false;  // we only use windowed browsers
		settings.root_cache_path = new File(appDir, "cef-cache").getAbsolutePath();
		settings.log_file = new File(appDir, "chromium.log").getAbsolutePath();
		settings.log_severity = CefSettings.LogSeverity.LOGSEVERITY_WARNING;
		String chrome = chromeVersion(releaseTag);
		if (chrome != null)
			settings.user_agent_product = "Chrome/"+chrome+" CyBrowser/"+version;

		// Windowed browsers are embedded in AWT's native window, which on Linux is
		// always an X11 window (XWayland under Wayland).  Left alone, Chromium picks
		// its Wayland backend in a Wayland session and then can't embed at all.
		if (System.getProperty("os.name", "").toLowerCase().startsWith("linux"))
			b.addJcefArgs("--ozone-platform=x11");

		b.setAppHandler(new MavenCefAppHandlerAdapter() {});
		builder = b;
		return b;
	}

	private static String chromeVersion(String releaseTag) {
		Matcher m = Pattern.compile("chromium-([0-9.]+)").matcher(releaseTag);
		return m.find() ? m.group(1) : null;
	}

	// Remove natives extracted by earlier versions of the app
	private void removeOldInstalls(File current) {
		File[] dirs = appDir.listFiles(f -> f.isDirectory() && f.getName().startsWith(INSTALL_PREFIX));
		if (dirs == null) return;
		for (File dir: dirs) {
			if (!dir.equals(current)) {
				logger.info("CyBrowser: removing old Chromium install "+dir);
				deleteRecursively(dir);
			}
		}
	}

	// Remove what we (1.4.0) put in the per-version folders, and the folders
	// themselves when that leaves them empty (other than the current one, which
	// Cytoscape created)
	private void removeVersionedLeftovers() {
		File parent = versionedDir.getParentFile();
		File[] dirs = parent == null ? null :
			parent.listFiles(f -> f.isDirectory() && f.getName().startsWith(DIR_NAME+"-"));
		if (dirs == null) return;
		for (File dir: dirs) {
			File[] files = dir.listFiles();
			if (files == null) continue;
			for (File f: files) {
				String name = f.getName();
				if (name.startsWith(INSTALL_PREFIX) || java.util.Arrays.asList(OUR_FILES).contains(name)) {
					logger.info("CyBrowser: removing "+f);
					deleteRecursively(f);
				}
			}
			String[] left = dir.list();
			if (!dir.equals(versionedDir) && left != null && left.length == 0)
				dir.delete();
		}
	}

	private static void deleteRecursively(File f) {
		File[] children = f.listFiles();
		if (children != null)
			for (File c: children)
				deleteRecursively(c);
		f.delete();
	}

	public static void runOnEDT(Runnable r) {
		if (SwingUtilities.isEventDispatchThread())
			r.run();
		else
			SwingUtilities.invokeLater(r);
	}
}
