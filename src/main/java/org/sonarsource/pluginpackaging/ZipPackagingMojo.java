/*
 * SonarQube Server :: Packaging Maven Plugin
 * Copyright (C) SonarSource Sàrl
 * mailto:info AT sonarsource DOT com
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.sonarsource.pluginpackaging;

import java.io.File;
import java.io.IOException;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.codehaus.plexus.archiver.zip.ZipArchiver;
import org.codehaus.plexus.util.DirectoryScanner;

import static java.lang.String.format;

/**
 * Builds a ZIP-packaged plugin artifact, with layout:
 * <pre>
 * my-plugin-1.0.zip
 * ├── resources/   (this module's own processed Maven resources, any layout the author chooses; a warning is
 * │                 logged if the same content is also found in the plugin JAR)
 * └── plugin/
 *     └── my-plugin-1.0.jar   (the plugin module's JAR, content and manifest unchanged, but always named after
 *                              this ZIP module's finalName, see below)
 * </pre>
 * This goal runs in its own, dedicated module &mdash; separate from the one that builds the plugin JAR &mdash;
 * whose only job is building this ZIP. That module must declare exactly one dependency of type
 * {@code sonar-plugin} (pointing at the plugin module) and nothing else of that type; this goal wraps that
 * dependency's resolved JAR file, whatever it ends up being after the plugin module's own build &mdash;
 * including any {@code package}-phase plugin that rewrites the JAR in place there, e.g.
 * {@code maven-shade-plugin} &mdash; is completely finished. Maven's reactor guarantees that happens before
 * this module even starts, so there is no phase- or execution-ordering concern to manage here at all.
 * <p>
 * Whatever the plugin module's JAR file is called, it is stored in the ZIP as {@code plugin/<finalName>.jar},
 * where {@code finalName} is this ZIP module's own {@code project.build.finalName} (by default
 * {@code <artifactId>-<version>}), without any {@code classifier}. So the JAR and the ZIP always share the same
 * base name, e.g. {@code my-plugin-1.0.zip} contains {@code plugin/my-plugin-1.0.jar}, which lets consumers of the
 * ZIP (e.g. the release pipeline publishing it to binaries.sonarsource.com) locate the plugin JAR without
 * having to know how the plugin module names it.
 * <p>
 * With {@code <packaging>sonar-plugin-zip</packaging>} on that dedicated module, this goal runs implicitly in
 * the {@code package} phase, with no {@code <execution>} needed: the built ZIP becomes the module's primary
 * artifact (unless a {@code classifier} is set, in which case it's attached instead, same as
 * {@link SonarPluginMojo}'s JAR). {@link #resourcesDirectory} can simply be set in this plugin's top-level
 * {@code <configuration>}.
 */
@Mojo(name = "zip", defaultPhase = LifecyclePhase.PACKAGE, requiresDependencyResolution = ResolutionScope.COMPILE, threadSafe = true)
public class ZipPackagingMojo extends AbstractSonarMojo {

  private static final String[] DEFAULT_EXCLUDES = {"**/package.html"};
  private static final String[] DEFAULT_INCLUDES = {"**/**"};
  private static final String ZIP_PLUGIN_ENTRY_PREFIX = "plugin/";
  private static final String ZIP_RESOURCES_ENTRY_PREFIX = "resources/";

  @Component(role = org.codehaus.plexus.archiver.Archiver.class, hint = "zip")
  protected ZipArchiver zipArchiver;

  /**
   * Directory whose content is copied verbatim under {@code resources/} in the ZIP artifact, using the default
   * include/exclude patterns. Defaults to this module's own <i>processed</i> Maven resources output
   * ({@code target/classes}, i.e. {@code ${project.build.outputDirectory}}) rather than its raw
   * {@code src/main/resources}: this packaging's lifecycle mapping binds {@code process-resources}
   * specifically so this parameter benefits from the ordinary Maven resources machinery for free &mdash;
   * filtering, extra resource roots added via e.g. build-helper-maven-plugin, resources generated by another
   * plugin execution earlier in the build, etc. &mdash; rather than this goal re-implementing any of that.
   * There's no required subfolder or naming convention: whatever layout {@code src/main/resources} (or
   * whatever else populates {@code target/classes}) has, {@code resources/} in the ZIP gets the same layout.
   * <p>
   * This content is not automatically related to the plugin module's JAR at all: they're built from separate
   * modules, each with their own resources. If the exact same relative path turns out to be present in the
   * plugin JAR too (most likely because this parameter was pointed back at the plugin module's own resources
   * output, e.g. to keep serving some of them from there as well), a build warning is logged recommending it
   * be excluded from the JAR, in the plugin module, to avoid shipping the same resources in both artifacts. If
   * the directory does not exist, the produced ZIP simply has no {@code resources/} entries.
   */
  @Parameter(property = "sonar.resourcesDirectory", defaultValue = "${project.build.outputDirectory}")
  private File resourcesDirectory;

  @Override
  public void execute() throws MojoExecutionException {
    File jarFile = getSonarPluginDependency().getFile();
    if (jarFile == null || !jarFile.isFile()) {
      throw new MojoExecutionException(format("Cannot build zip artifact: the '%s'-typed dependency has no "
        + "resolved JAR file ('%s'). Make sure that module was built before this one, e.g. by running the "
        + "reactor build from the root.", SONAR_PLUGIN_TYPE, jarFile));
    }
    warnIfResourcesDirectoryDuplicatedInJar(jarFile);
    File zipFile = createZipArchive(jarFile);
    String classifier = getClassifier();
    if (classifier != null) {
      projectHelper.attachArtifact(getProject(), "zip", classifier, zipFile);
    } else {
      getProject().getArtifact().setFile(zipFile);
    }
  }

  /**
   * Finds this module's single dependency of type {@code sonar-plugin} &mdash; the plugin module whose JAR
   * this goal wraps into the ZIP. Fails if there isn't exactly one, since there would otherwise be no
   * unambiguous way to pick which one to wrap.
   */
  private Artifact getSonarPluginDependency() throws MojoExecutionException {
    Set<Artifact> sonarPluginDependencies = getDependencyArtifacts().stream()
      .filter(dependency -> SONAR_PLUGIN_TYPE.equals(dependency.getType()))
      .collect(Collectors.toSet());
    if (sonarPluginDependencies.size() != 1) {
      throw new MojoExecutionException(format("This module must declare exactly one dependency of type '%s' "
        + "(the plugin module whose JAR this goal wraps into the ZIP): found %d. Declare a <dependency> on "
        + "your plugin module with <type>%s</type>, and nothing else of that type.",
        SONAR_PLUGIN_TYPE, sonarPluginDependencies.size(), SONAR_PLUGIN_TYPE));
    }
    return sonarPluginDependencies.iterator().next();
  }

  /**
   * Warns when {@link #resourcesDirectory}'s content is also found in the plugin JAR under the exact same
   * relative path. Both are, by default, packaged from each module's own {@code target/classes}, so a direct
   * relative-path comparison is enough; no naming convention is assumed on either side.
   */
  private void warnIfResourcesDirectoryDuplicatedInJar(File jarFile) {
    if (!resourcesDirectory.isDirectory()) {
      return;
    }
    DirectoryScanner scanner = new DirectoryScanner();
    scanner.setBasedir(resourcesDirectory);
    scanner.setIncludes(DEFAULT_INCLUDES);
    scanner.setExcludes(DEFAULT_EXCLUDES);
    scanner.scan();
    try (ZipFile jar = new ZipFile(jarFile)) {
      for (String resourceFile : scanner.getIncludedFiles()) {
        String jarEntryName = resourceFile.replace(File.separatorChar, '/');
        if (jar.getEntry(jarEntryName) != null) {
          getLog().warn(format("Resources directory '%s' is also packaged inside the plugin JAR ('%s'): its "
            + "content is included twice, in both the JAR and the ZIP's 'resources/' folder. Remove those "
            + "resources from the plugin module (or exclude them there via the 'sonar-plugin' goal's "
            + "'excludes' parameter) to avoid the duplication.",
            resourcesDirectory, jarFile));
          return;
        }
      }
    } catch (IOException e) {
      getLog().debug(format("Could not inspect '%s' to check for resources duplicated in the plugin JAR", jarFile), e);
    }
  }

  private static File getZipFile(File basedir, String finalName, String classifier) {
    return new File(basedir, finalName + getClassifierSuffix(classifier) + ".zip");
  }

  private File createZipArchive(File jarFile) {
    File zipFile = getZipFile(getOutputDirectory(), getFinalName(), getClassifier());
    zipArchiver.setDestFile(zipFile);
    try {
      zipArchiver.addFile(jarFile, ZIP_PLUGIN_ENTRY_PREFIX + getFinalName() + ".jar");
      if (resourcesDirectory.isDirectory()) {
        zipArchiver.addDirectory(resourcesDirectory, ZIP_RESOURCES_ENTRY_PREFIX, DEFAULT_INCLUDES, DEFAULT_EXCLUDES);
      } else {
        getLog().debug(format("No resources directory found at '%s'; zip will have no 'resources/' entries", resourcesDirectory));
      }
      zipArchiver.createArchive();
      return zipFile;
    } catch (Exception e) {
      throw new IllegalStateException("Fail to build SonarQube plugin zip", e);
    }
  }
}
