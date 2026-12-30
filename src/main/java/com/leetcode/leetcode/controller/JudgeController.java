package com.leetcode.leetcode.controller;

import com.leetcode.leetcode.entity.Problem;
import com.leetcode.leetcode.entity.Submission;
import com.leetcode.leetcode.entity.SubmissionResult;
import com.leetcode.leetcode.entity.User;
import com.leetcode.leetcode.repository.ProblemRepository;
import com.leetcode.leetcode.repository.SubmissionRepository;
import com.leetcode.leetcode.service.JudgeService;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

@Controller
public class JudgeController {

    @Autowired
    JudgeService judgeService;

    @Autowired
    ProblemRepository pr;

    @Autowired
    SubmissionRepository submissionRepository;

    @PostMapping("/problem/{id}/submit")
    public String judge(@PathVariable("id") long id,
                        @RequestParam("sourceCode") String sourceCode,
                        HttpSession session) {
        User cur = (User) session.getAttribute("user");
        if (cur == null) {
            return "redirect:/login";
        }
        Problem problem = pr.findById(id)
                .orElseThrow(() -> new RuntimeException("Problem not found"));

        Submission submission = new Submission();
        submission.setSourceCode(sourceCode);
        submission.setUser(cur);
        submission.setProblem(problem);
        submission.setResult("PENDING");
        submission = submissionRepository.save(submission);

        judgeService.submitAsync(submission.getId(), problem.getId(), sourceCode);

        return "redirect:/submission/" + submission.getId();
    }

    @GetMapping("/submission/{submissionId}")
    public String result(@PathVariable("submissionId") long submissionId,
                         HttpSession session,
                         Model model) {
        User cur = (User) session.getAttribute("user");
        if (cur == null) {
            return "redirect:/login";
        }
        Submission submission = submissionRepository.findById(submissionId)
                .orElseThrow(() -> new RuntimeException("Submission not found"));

        SubmissionResult result = judgeService.getCachedResult(submissionId);
        if (result == null) {
            result = new SubmissionResult(submission.getResult(), List.of());
        }

        model.addAttribute("result", result);
        model.addAttribute("problem", submission.getProblem());
        model.addAttribute("sourceCode", submission.getSourceCode());

        return "result";
    }
}
