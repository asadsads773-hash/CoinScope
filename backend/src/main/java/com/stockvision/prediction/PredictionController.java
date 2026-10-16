package com.stockvision.prediction;

import static com.stockvision.prediction.PredictionModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/prediction")
public class PredictionController {
    private final PredictionService service;
    PredictionController(PredictionService service){this.service=service;}
    @GetMapping("/state") public State state(@RequestHeader("X-Paper-Account") String owner){return service.state(owner);}
    @PostMapping("/strategies") public Strategy save(@RequestHeader("X-Paper-Account") String owner,@RequestBody JsonNode input){return service.save(owner,input);}
    @PostMapping("/data/sync") public Task sync(@RequestHeader("X-Paper-Account") String owner,@RequestBody JsonNode input){return service.sync(owner,input);}
    @PostMapping("/models/train") public Task train(@RequestHeader("X-Paper-Account") String owner,@RequestBody JsonNode input){return service.train(owner,input);}
    @PostMapping("/backtests") public Task backtest(@RequestHeader("X-Paper-Account") String owner,@RequestBody JsonNode input){return service.backtest(owner,input);}
    @GetMapping("/tasks/{id}") public Task task(@RequestHeader("X-Paper-Account") String owner,@PathVariable String id){return service.task(owner,id);}
    @PostMapping("/predict") public Prediction predict(@RequestHeader("X-Paper-Account") String owner,@RequestBody JsonNode input){return service.predict(owner,input);}
    @ExceptionHandler(MissingRequestHeaderException.class) ProblemDetail header(){return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,"缺少 X-Paper-Account 账户 UUID。");}
    @ExceptionHandler(HttpMessageNotReadableException.class) ProblemDetail malformed(){return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,"预测请求 JSON 格式无效。");}
}
