import { createBrowserRouter, Navigate } from 'react-router-dom'
import LoginPage from '@/pages/LoginPage'
import MyTripsPage from '@/pages/MyTripsPage'
import OrdersPage from '@/pages/OrdersPage'
import PlanWorkspace from '@/pages/PlanWorkspace'
import PoiCenterPage from '@/pages/PoiCenterPage'
import Result from '@/pages/Result'

/** 收敛后的答辩主线路由：探索与POI / 行程规划 / 我的行程 / 我的订单 / 结果页 / 登录。 */
export const router = createBrowserRouter([
  { path: '/', element: <PlanWorkspace /> },
  { path: '/pois', element: <PoiCenterPage /> },
  { path: '/trips', element: <MyTripsPage /> },
  { path: '/orders', element: <OrdersPage /> },
  { path: '/result', element: <Result /> },
  { path: '/login', element: <LoginPage /> },
  { path: '*', element: <Navigate to="/" replace /> },
])
