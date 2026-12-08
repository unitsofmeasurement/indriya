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
package tech.units.indriya.function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;
import tech.units.indriya.spi.NumberSystem;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CalculusTest {
	@Test
	void testGetAvailable() {
		final List<NumberSystem> availableNumberSystems = Calculus.getAvailableNumberSystems();
		assertNotNull(availableNumberSystems);
		assertFalse(availableNumberSystems.isEmpty());
	}

	/**
	 * Verifies that the first access to Units succeeds on a worker whose context
	 * class loader cannot discover Indriya's NumberSystem.
	 *
	 * @param temporaryDirectory directory for the multi-release test JAR
	 * @throws Exception if class loading or the worker task fails
	 */
	@Test
	@EnabledForJreRange(min = JRE.JAVA_11)
	void initializesUnitsFromIsolatedForkJoinWorker(@TempDir final Path temporaryDirectory) throws Exception {
		final String service = "META-INF/services/tech.units.indriya.spi.NumberSystem";
		// A failed static initializer poisons its class loader, so each attempt needs a fresh one.
		try (final URLClassLoader application = new URLClassLoader(applicationClassPath(temporaryDirectory), null);
			 final URLClassLoader context = new URLClassLoader(new URL[0], null)) {
			assertNotNull(application.getResource(service));
			assertNull(context.getResource(service));

			// Inspect the selected class without initializing it before the worker runs.
			final Class<?> calculus = Class.forName("tech.units.indriya.function.Calculus", false, application);
			assertSame(application, calculus.getClassLoader());

			final URL calculusDotClass = calculus.getResource("Calculus.class");
			assertNotNull(calculusDotClass);
			assertTrue(calculusDotClass.toString().contains("META-INF/versions/11/"),
				"The regression must exercise the Java 11 multi-release implementation");
			final ForkJoinPool pool = poolWithContextLoader(context);

			try {
				final Object metre = pool.submit(() -> {
					assertInstanceOf(ForkJoinWorkerThread.class, Thread.currentThread());
					assertSame(context, Thread.currentThread().getContextClassLoader());
					final Class<?> units = Class.forName("tech.units.indriya.unit.Units", true, application);
					return units.getField("METRE").get(null);
				}).get(30, TimeUnit.SECONDS);
				assertNotNull(metre);

				// Types from the isolated loader cannot be cast to the test JVM's copies.
				final Class<?> unit = application.loadClass("javax.measure.Unit");
				assertEquals("m", unit.getMethod("getSymbol").invoke(metre));

				final Object system = calculus.getMethod("currentNumberSystem").invoke(null);
				assertEquals("tech.units.indriya.function.DefaultNumberSystem", system.getClass().getName());
			} finally {
				pool.shutdownNow();
				assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
			}
		}
	}

	/**
	 * Builds an isolated classpath containing the multi-release Indriya JAR and its dependencies.
	 *
	 * @param temporaryDirectory directory for a JAR when Maven supplies compiled classes
	 * @return URLs for the application loader
	 * @throws Exception if a classpath URL cannot be converted or the JAR cannot be created
	 */
	private static URL[] applicationClassPath(final Path temporaryDirectory) throws Exception {
		final URL mainClasses = Calculus.class.getProtectionDomain().getCodeSource().getLocation();
		final URL testClasses = CalculusTest.class.getProtectionDomain().getCodeSource().getLocation();
		final Path mainPath = new File(mainClasses.toURI()).toPath();

		// Directory classpaths do not select multi-release classes; use a JAR instead.
		URL indriya = mainClasses;
		if (Files.isDirectory(mainPath)) {
			final Path jar = createMultiReleaseJar(mainPath, temporaryDirectory.resolve("indriya.jar"));
			indriya = jar.toUri().toURL();
		}

		final List<URL> classPath = new ArrayList<>();
		classPath.add(indriya);

		// Surefire may put only its launcher on java.class.path.
		final String systemClassPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		for (final String entry : systemClassPath.split(File.pathSeparator)) {
			final URL url = new File(entry).toURI().toURL();
			// Keep dependencies, but do not reintroduce the unversioned classes or the tests.
			if (!url.equals(mainClasses) && !url.equals(testClasses)) {
				classPath.add(url);
			}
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
	 * Packages compiled output, including META-INF/versions, as a multi-release JAR.
	 *
	 * @param classes root directory of the compiled output
	 * @param jar destination JAR
	 * @return the destination path
	 * @throws IOException if the compiled files cannot be read or the JAR cannot be written
	 */
	private static Path createMultiReleaseJar(final Path classes, final Path jar) throws IOException {
		final Manifest manifest = new Manifest();
		manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		manifest.getMainAttributes().putValue("Multi-Release", "true");

		try (final JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar), manifest);
			 final Stream<Path> files = Files.walk(classes)) {
			final Iterator<Path> iterator = files.filter(Files::isRegularFile).iterator();
			while (iterator.hasNext()) {
				final Path file = iterator.next();
				final String name = classes.relativize(file).toString().replace(File.separatorChar, '/');
				// JarOutputStream already wrote the manifest with Multi-Release enabled.
				if (!name.equalsIgnoreCase("META-INF/MANIFEST.MF")) {
					output.putNextEntry(new JarEntry(name));
					Files.copy(file, output);
					output.closeEntry();
				}
			}
		}

		return jar;
	}
}
