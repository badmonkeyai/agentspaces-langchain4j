/*
 * Copyright 2026 Bad Monkey, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.badmonkey.agentspaces.runtime;

import ai.badmonkey.agentspaces.bootstrap.BootstrapSettings;
import ai.badmonkey.agentspaces.bootstrap.chain.BootstrapTree;
import ai.badmonkey.agentspaces.spring.AgentSpacesProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.util.List;

/** Core properties plus the external bootstrap blocks consumed by the plain JVM runtime. */
public class RuntimeProperties extends AgentSpacesProperties {
    private BootstrapSettings bootstrap;

    public BootstrapSettings getBootstrap() {
        return bootstrap;
    }

    public void setBootstrap(BootstrapSettings bootstrap) {
        this.bootstrap = bootstrap;
    }

    @Override
    @JsonDeserialize(contentAs = Group.class)
    public void setGroups(List<AgentSpacesProperties.Group> groups) {
        super.setGroups(groups);
    }

    /** A group with the same bootstrap settings as the fleet-wide block. */
    public static class Group extends AgentSpacesProperties.Group {
        private BootstrapSettings bootstrap;

        public BootstrapSettings getBootstrap() {
            return bootstrap;
        }

        public void setBootstrap(BootstrapSettings bootstrap) {
            this.bootstrap = bootstrap;
        }
    }

    /** The shared composer's input, including programmatically configured groups. */
    public static BootstrapTree bootstrapTree(AgentSpacesProperties properties) {
        BootstrapTree tree = new BootstrapTree();
        if (properties instanceof RuntimeProperties runtime) {
            tree.setBootstrap(runtime.getBootstrap());
        }
        tree.setGroups(properties.getGroups().stream().map(group -> {
            BootstrapTree.Group entry = new BootstrapTree.Group();
            entry.setName(group.getName());
            if (group instanceof Group runtime) {
                entry.setBootstrap(runtime.getBootstrap());
            }
            return entry;
        }).toList());
        return tree;
    }
}
