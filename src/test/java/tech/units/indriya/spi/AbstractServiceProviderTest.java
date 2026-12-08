/*
 * Units of Measurement Reference Implementation
 * Copyright (c) 2005-2026, Jean-Marie Dautelle, Werner Keil, Otavio Santana.
 *
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions
 *    and the following disclaimer in the documentation and/or other materials provided with the distribution.
 *
 * 3. Neither the name of JSR-385, Indriya nor the names of their contributors may be used to endorse or promote products
 *    derived from this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO,
 * THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED
 * AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE,
 * EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package tech.units.indriya.spi;

import org.junit.jupiter.api.Test;

import javax.measure.spi.ServiceProvider;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AbstractServiceProviderTest {
	/**
	 * Verifies service discovery when Indriya and unit-api share an isolated loader.
	 *
	 * @throws Exception if class loading or the worker task fails
	 */
	@Test
	void discoversServicesFromIsolatedForkJoinWorker() throws Exception {
		assertServicesDiscovered(false);
	}

	/**
	 * Verifies service discovery when a parent loader owns unit-api but cannot see
	 * Indriya's service registrations.
	 *
	 * @throws Exception if class loading or the worker task fails
	 */
	@Test
	void discoversServicesWhenUnitApiIsLoadedByParent() throws Exception {
		assertServicesDiscovered(true);
	}

	/**
	 * Checks both service getters on a worker with an unrelated context loader.
	 *
	 * @param sharedApi whether to load unit-api in the parent rather than the application
	 * @throws Exception if class loading or the worker task fails
	 */
	private void assertServicesDiscovered(final boolean sharedApi) throws Exception {
		final URL api = ServiceProvider.class.getProtectionDomain().getCodeSource().getLocation();
		final URL[] parentClassPath = sharedApi ? new URL[]{api} : new URL[0];
		// Neither loader delegates to the test JVM; every scenario starts with fresh classes.
		try (final URLClassLoader parent = new URLClassLoader(parentClassPath, null);
			 final URLClassLoader application = new URLClassLoader(applicationClassPath(sharedApi), parent);
			 final URLClassLoader context = new URLClassLoader(new URL[0], null)) {
			// The API loader may know the interfaces without knowing their implementations.
			final ClassLoader apiLoader = sharedApi ? parent : application;
			for (final String service : new String[]{"javax.measure.spi.FormatService", "javax.measure.spi.SystemOfUnitsService"}) {
				final String registration = "META-INF/services/" + service;
				assertNotNull(application.getResource(registration));
				assertNull(parent.getResource(registration));
				assertNull(context.getResource(registration));
				assertSame(apiLoader, application.loadClass(service).getClassLoader());
			}

			final ForkJoinPool pool = poolWithContextLoader(context);
			try {
				pool.submit(() -> {
					assertSame(context, Thread.currentThread().getContextClassLoader());

					final Class<?> providerClass = application.loadClass("tech.units.indriya.spi.DefaultServiceProvider");
					assertSame(application, providerClass.getClassLoader());

					// Reflection avoids mixing isolated types with the test JVM's copies.
					final Object provider = providerClass.getConstructor().newInstance();
					assertAll(
						() -> assertService(providerClass, provider, "getFormatService",
							"tech.units.indriya.format.DefaultFormatService"),
						() -> assertService(providerClass, provider, "getSystemOfUnitsService",
							"tech.units.indriya.unit.DefaultSystemOfUnitsService"));

					return null;
				}).get(30, TimeUnit.SECONDS);
			} finally {
				pool.shutdownNow();
				assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
			}
		}
	}

	/**
	 * Collects Indriya and its dependencies without exposing the test classes.
	 *
	 * @param sharedApi whether to leave unit-api exclusively in the parent loader
	 * @return URLs for the application loader
	 * @throws Exception if a classpath entry cannot be converted to a URL
	 */
	@SuppressWarnings("UrlHashCode")
	private static URL[] applicationClassPath(final boolean sharedApi) throws Exception {
		final URL api = ServiceProvider.class.getProtectionDomain().getCodeSource().getLocation();
		final URL mainClasses = AbstractServiceProvider.class.getProtectionDomain().getCodeSource().getLocation();
		final URL testClasses = AbstractServiceProviderTest.class.getProtectionDomain().getCodeSource().getLocation();

		final List<URL> classPath = new ArrayList<>();
		classPath.add(mainClasses);

		// Surefire may put only its launcher on java.class.path.
		final String systemClassPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		for (final String entry : systemClassPath.split(File.pathSeparator)) {
			final URL url = new File(entry).toURI().toURL();
			if (url.equals(mainClasses) || url.equals(testClasses)) {
				continue;
			}

			// The parent must be the only source of API classes in the shared-API scenario.
			if (sharedApi && url.equals(api)) {
				continue;
			}

			classPath.add(url);
		}

		return classPath.toArray(new URL[0]);
	}

	/**
	 * Creates a single-worker pool with an explicitly chosen context class loader.
	 *
	 * @param context loader to install on the worker
	 * @return a pool that the caller must shut down
	 */
	private static ForkJoinPool poolWithContextLoader(final ClassLoader context) {
		return new ForkJoinPool(1, owner -> {
			final ForkJoinWorkerThread worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(owner);
			worker.setContextClassLoader(context);
			return worker;
		}, null, false);
	}

	/**
	 * Verifies the selected implementation and that repeated lookup reuses it.
	 *
	 * @param providerClass provider class from the isolated loader
	 * @param provider provider instance to query
	 * @param method name of the service getter
	 * @param expectedClass expected implementation class name
	 * @throws Exception if the getter cannot be invoked
	 */
	private static void assertService(final Class<?> providerClass, final Object provider, final String method, final String expectedClass) throws Exception {
		final Object service = providerClass.getMethod(method).invoke(provider);
		assertNotNull(service, method);
		assertEquals(expectedClass, service.getClass().getName());
		assertSame(service, providerClass.getMethod(method).invoke(provider), "The selected service should be cached");
	}
}
