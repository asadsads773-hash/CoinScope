package com.stockvision.prediction;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.stockvision.common.ApiExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PredictionControllerTest {
    PredictionService service;MockMvc mvc;
    @BeforeEach void setup(){service=mock(PredictionService.class);mvc=MockMvcBuilders.standaloneSetup(new PredictionController(service)).setControllerAdvice(new ApiExceptionHandler()).build();}
    @Test void everyEndpointRequiresOwnerHeader()throws Exception{
        mvc.perform(get("/api/prediction/state")).andExpect(status().isBadRequest());mvc.perform(get("/api/prediction/tasks/11111111-1111-4111-8111-111111111111")).andExpect(status().isBadRequest());
        for(String path:new String[]{"strategies","data/sync","models/train","backtests","predict"})mvc.perform(post("/api/prediction/"+path).contentType("application/json").content("{}")).andExpect(status().isBadRequest());verifyNoInteractions(service);
    }
    @Test void malformedJsonDoesNotAdmitATask()throws Exception{mvc.perform(post("/api/prediction/models/train").header("X-Paper-Account","11111111-1111-4111-8111-111111111111").contentType("application/json").content("{broken")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("预测请求 JSON 格式无效。"));verifyNoInteractions(service);}
}
