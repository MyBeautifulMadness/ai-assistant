package com.aiassistant.contracts.system;

import java.util.List;
import com.aiassistant.contracts.common.ExecutionContext;

public interface InstructionProvider {
    List<InstructionDocument> resolveAgents(ExecutionContext context);
    List<SkillDescriptor> listSkills(ExecutionContext context);
    InstructionDocument loadSkill(String skillName, ExecutionContext context);
}
